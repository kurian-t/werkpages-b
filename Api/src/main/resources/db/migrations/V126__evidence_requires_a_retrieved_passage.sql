-- EVIDENCE MEANS A PASSAGE SOMEBODY CAN GO AND READ.
--
-- V125 shipped candidate_evidence with three outcomes and a rule that a
-- 'supports' row must name a url. That is not enough, and the gap is precise:
-- the url came out of a search result and the excerpt came out of the model's
-- own prose, so a row could read
--
--     outcome  supports
--     url      https://example.com/news/2021/some-article
--     excerpt  "Jane Okafor: the article describes her as operations lead at
--               Acme, which supports the submission."
--
-- and nothing in that row was ever retrieved from that page. A sentence a model
-- wrote about a page is not a passage from it, and publishing somebody's
-- employment on the strength of one is publishing on an assertion about an
-- assertion.
--
-- So this migration adds the thing that was missing - whether a passage was
-- actually fetched from the url and found to name this person at this employer -
-- and makes a positive finding impossible without it.
--
-- WHAT CHANGES
--
--   1. a fourth outcome, 'unverified'. A model claimed support and nothing was
--      retrieved to back it. It is NOT an absence: see below.
--   2. passage_verified, verification, verified_at, http_status: how the
--      passage was established, or why it was not.
--   3. CHECK: outcome = 'supports' REQUIRES passage_verified.
--
-- WHY 'unverified' RATHER THAN FOLDING IT INTO 'nothing_found'
--
-- Because they are different facts and one of them suppresses work.
--
--   nothing_found  a search ran and found nothing relevant. The search IS the
--                  evidence for an absence, so this is a real finding and it
--                  is cached for 30 days. Not re-asking is the whole saving:
--                  roughly 950 of the 1,098 verdicts bought on 2026-12-02 were
--                  this, and nothing recorded them, so every pass re-paid to
--                  rediscover the same absence.
--
--   unverified     a model asserted support and no passage stands behind it.
--                  Nothing has been established either way. Recording it as an
--                  absence would be a lie in the cheap direction: it would
--                  stop the claim ever being researched properly, because the
--                  negative cache would answer for it.
--
-- So 'unverified' is excluded from the negative cache in code (see
-- hasFreshAnswer) and can never satisfy a publication gate. It is kept rather
-- than discarded because an operator looking at a candidate should be able to
-- see that a model once claimed support and that it did not hold up.
--
-- THE IMPORTED 2026-12-02 VERDICTS
--
-- Those that claimed corroboration import as 'unverified' with
-- verification = 'not_attempted'. They were produced by prompt versions 3 and 4
-- under no decision policy, their url is a search result and their excerpt is
-- prose; re-fetching four thousand pages to grade them retrospectively would
-- cost more than researching the claims properly when they next come up, which
-- is what will now happen because an unverified row does not suppress research.
--
-- ADDITIVE AND BACKWARD COMPATIBLE
--
-- Four nullable-or-defaulted columns on a table created three migrations ago
-- and read by nothing outside this pipeline. Section 10's safe list.

ALTER TABLE candidate_evidence
  -- Whether a document was actually retrieved from url and found to contain a
  -- passage naming this claim's subject. The gate for 'supports'.
  ADD COLUMN passage_verified BOOLEAN NOT NULL DEFAULT FALSE,

  -- HOW it was established, or why it was not. Fixed vocabulary:
  --   fetched_and_matched  retrieved, and a passage names the person and the
  --                        employer close enough together to be about both
  --   subject_absent       retrieved, and the person is not named on the page
  --   relationship_absent  retrieved, the person is named, the employer is not
  --                        near them. An article naming a company, a person and
  --                        a job title establishes NONE of the three
  --                        relationships between them
  --   fetch_failed         the page could not be retrieved
  --   blocked_host         the host is one this product may not read. Checked
  --                        again at fetch time because the list can gain a host
  --                        between a search and a later read
  --   refused_address      the url resolved to a private or loopback address
  --   not_attempted        imported, or fetching is switched off
  ADD COLUMN verification TEXT,

  ADD COLUMN verified_at   TIMESTAMPTZ,
  ADD COLUMN http_status   INT;

-- Any row already carrying 'supports' without a retrieved passage becomes
-- unverified rather than failing the constraint below. There are none in
-- production - V125 has never been deployed - and this exists so that a local
-- or staging database built before today migrates rather than refusing.
UPDATE candidate_evidence
   SET outcome = 'unverified',
       verification = COALESCE(verification, 'not_attempted')
 WHERE outcome = 'supports' AND NOT passage_verified;

ALTER TABLE candidate_evidence DROP CONSTRAINT evidence_outcome;
ALTER TABLE candidate_evidence
  ADD CONSTRAINT evidence_outcome CHECK
    (outcome IN ('supports','contradicts','nothing_found','unverified')),

  -- THE RULE THIS MIGRATION EXISTS FOR. A positive finding has a passage
  -- behind it, enforced here and not only in the service, because the service
  -- is one writer and the table is the thing every writer passes through.
  ADD CONSTRAINT evidence_supports_is_verified CHECK
    (outcome <> 'supports' OR passage_verified),

  -- And the converse: nothing may claim a verified passage without a page it
  -- came from. 'nothing_found' already has no url, so it cannot.
  ADD CONSTRAINT evidence_verified_has_url CHECK
    (NOT passage_verified OR url IS NOT NULL),

  ADD CONSTRAINT evidence_verification_known CHECK
    (verification IS NULL OR verification IN
      ('fetched_and_matched','subject_absent','relationship_absent',
       'fetch_failed','blocked_host','refused_address','not_attempted'));

COMMENT ON COLUMN candidate_evidence.passage_verified IS
  'A document was retrieved from url and a passage in it names this claim''s subject. '
  'Required for outcome = supports. A model asserting support is not this.';
COMMENT ON COLUMN candidate_evidence.verification IS
  'How the passage was established, or why it was not. unverified + not_attempted is an '
  'imported 2026-12-02 verdict: a prior, never a finding, and it does not suppress research.';
