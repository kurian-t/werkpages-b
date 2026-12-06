-- ============================================================================
-- V125  CANDIDATE EVIDENCE, DECISIONS AND THE AI BUDGET LEDGER
--
-- Phase 3: what the pipeline found, what it decided, and what it is allowed to
-- spend finding out.
--
-- THE NUMBER THIS MIGRATION EXISTS BECAUSE OF
--
-- On 2026-12-02 the manager auto review produced 1,098 verdicts in five hours
-- and cost about $30. Roughly 950 of them were `approve` on rows that were
-- already published, where the verdict could not change anything. There was no
-- budget, no cap, no cache and no record of what had already been asked, so the
-- same absence was rediscovered and paid for repeatedly.
--
-- Three tables answer that:
--
--   candidate_evidence     what research established, keyed on the CLAIM so
--                          every candidate at one employer reuses what the
--                          first one established about that employer
--   candidate_decisions    append-only audit: what was decided, by whom, under
--                          which policy version, and why
--   ai_budget_days         a hard daily cap per workstream, enforced by one
--                          atomic UPDATE rather than by hope
-- ============================================================================

-- ----------------------------------------------------------------------------
-- candidate_evidence
--
-- KEYED ON THE CLAIM, NOT THE CANDIDATE. "Generac exists, here is its site" is
-- reusable by every candidate at Generac forever, and "searched for this name
-- at this company and found nothing" is reusable for 30 days. That is what
-- makes the system cheaper as the directory grows rather than more expensive:
-- the hundredth candidate at an employer reuses the first one's answer.
--
-- A NEGATIVE RESULT IS EVIDENCE. The overwhelming majority of those 1,098
-- verdicts said, in effect, "nothing public supports this". Not caching that is
-- what made the job re-pay to rediscover the same absence on every pass.
-- ----------------------------------------------------------------------------
CREATE TABLE candidate_evidence (
    id             BIGSERIAL PRIMARY KEY,

    -- company_exists     does this employer exist at all
    -- person_at_company  does this person work there
    -- title_at_company   does this person hold this title there
    --
    -- Three claims, not one, because an article naming a company, a person and
    -- a job title establishes NONE of the three relationships between them, and
    -- a single "is this true" claim cannot express which of them was checked.
    claim_kind     TEXT NOT NULL,

    -- The normalised subject of the claim, built by the application so that two
    -- spellings of one employer share a cache entry. Formats, fixed:
    --   company_exists     "<normalized_company>"
    --   person_at_company  "<normalized_name>@<normalized_company>"
    --   title_at_company   "<normalized_name>@<normalized_company>#<normalized_title>"
    claim_key      TEXT NOT NULL,

    -- supports | contradicts | nothing_found
    --
    -- CONTRADICTS IS CONSULTED, which it was not in an earlier draft. Evidence
    -- that argues against a claim blocks automatic publication until resolved
    -- and escalates the candidate. Storing a contradiction and never reading it
    -- is theatre.
    outcome        TEXT NOT NULL,

    -- NULL only when nothing was found. "I read a page that supports it" with
    -- no page named is not evidence.
    url            TEXT,

    -- REQUIRED FOR A POSITIVE FINDING, and validated at the point of use to
    -- contain the claim's subject. A model-generated `supports` with nothing
    -- quoted is an assertion about an assertion.
    excerpt        TEXT,

    -- Freshness is by claim kind, enforced in code against this:
    --   company_exists      indefinitely. Companies do not stop having existed
    --   person_at_company   90 days. People change jobs
    --   title_at_company    90 days. Titles change more often than employers
    --   nothing_found       30 days. An absence is weaker evidence than a
    --                       presence and deserves to decay faster
    retrieved_at   TIMESTAMPTZ NOT NULL DEFAULT now(),

    model          TEXT,
    prompt_version INT,

    -- Where this came from, because a verdict imported from the 2026-12-02
    -- manager_auto_reviews run is a prior rather than a finding under the
    -- current rules, and the two must stay distinguishable.
    --   research           produced by this pipeline's research stage
    --   imported_verdict   derived from manager_auto_reviews. Evidence only,
    --                      never a decision: those were produced by prompt
    --                      versions 3 and 4, on single rows, under no policy
    source         TEXT NOT NULL DEFAULT 'research',

    CONSTRAINT evidence_claim_kind CHECK
      (claim_kind IN ('company_exists','person_at_company','title_at_company')),
    CONSTRAINT evidence_outcome CHECK
      (outcome IN ('supports','contradicts','nothing_found')),
    CONSTRAINT evidence_source CHECK
      (source IN ('research','imported_verdict')),

    -- A finding names its page. An absence cannot.
    CONSTRAINT evidence_supports_has_url CHECK
      (outcome = 'nothing_found' OR url IS NOT NULL),
    CONSTRAINT evidence_nothing_found_has_no_url CHECK
      (outcome <> 'nothing_found' OR url IS NULL)
);

-- The cache lookup: newest first for one claim.
CREATE INDEX candidate_evidence_claim
    ON candidate_evidence (claim_kind, claim_key, retrieved_at DESC);

-- Erasure. A removal request has to find the rows whose claim_key names the
-- person, and that is a prefix or substring scan on a normalised name.
CREATE INDEX candidate_evidence_key_trgm
    ON candidate_evidence USING gin (claim_key gin_trgm_ops);

COMMENT ON TABLE candidate_evidence IS
  'What research established about a CLAIM, not about a candidate, so every candidate '
  'making the same claim reuses it. Negative results are cached for 30 days: not caching '
  'them is what made the 2026-12-02 run re-pay to rediscover the same absence.';
COMMENT ON COLUMN candidate_evidence.source IS
  'imported_verdict rows came from manager_auto_reviews and are a PRIOR, never a decision: '
  'they were produced by prompt versions 3 and 4 under no decision policy.';

-- ----------------------------------------------------------------------------
-- candidate_decisions
--
-- APPEND-ONLY AUDIT, and the longest-lived table in the pipeline. It may
-- outlive the content it decided about: after erasure it holds the decision,
-- its policy version and its reason, and none of the erased values.
-- ----------------------------------------------------------------------------
CREATE TABLE candidate_decisions (
    id             BIGSERIAL PRIMARY KEY,
    candidate_id   BIGINT NOT NULL REFERENCES manager_candidates(id) ON DELETE CASCADE,

    -- THE REVISION THE DECISION WAS COMPUTED FROM. Recorded so a stale decision
    -- is recognisable as stale afterwards, not only at the moment it is applied.
    candidate_revision INT NOT NULL,

    action         TEXT NOT NULL,

    -- 'engine' or 'admin'. Never inferred from whether admin_user_id is set:
    -- an engine decision has no admin and an admin decision made through a
    -- script might not either, and conflating them would make the audit lie
    -- about who published somebody's employment.
    decided_by     TEXT NOT NULL,
    admin_user_id  UUID REFERENCES users(id) ON DELETE SET NULL,

    -- The publication policy in force. A policy change does not relabel past
    -- decisions.
    policy_version INT NOT NULL,

    -- Prose, required. A decision with no stated reason is unreviewable, and
    -- the reason is what survives erasure.
    reason         TEXT NOT NULL,

    -- Which evidence rows the decision rested on.
    evidence_ids   BIGINT[],

    -- SHADOW DECISIONS. True when the engine evaluated a policy that is not
    -- enabled and recorded what it WOULD have done. Shadow mode tells you what
    -- a policy would have published; it cannot tell you how often that would
    -- have been wrong, which needs independent ground truth. The column exists
    -- so a shadow decision can never be mistaken for an act.
    shadow         BOOLEAN NOT NULL DEFAULT FALSE,

    -- For split and combine, the candidate on the other side of the operation,
    -- so the lineage is readable from the audit alone.
    counterpart_candidate_id BIGINT REFERENCES manager_candidates(id) ON DELETE SET NULL,

    decided_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT candidate_decision_action CHECK (action IN
      ('publish','associate','correct','dismiss','defer','escalate',
       'split','combine','undo','lock','unlock','expire')),
    CONSTRAINT candidate_decision_decider CHECK (decided_by IN ('engine','admin')),

    -- An admin action names the admin. Without this the audit cannot answer
    -- "who decided this", which is the question it exists for.
    CONSTRAINT candidate_decision_admin_named CHECK
      (decided_by <> 'admin' OR admin_user_id IS NOT NULL),

    -- A shadow decision is an engine evaluation. An admin never acts in shadow.
    CONSTRAINT candidate_decision_shadow_is_engine CHECK
      (NOT shadow OR decided_by = 'engine'),

    -- Split and combine name their counterpart.
    CONSTRAINT candidate_decision_lineage_named CHECK
      (action NOT IN ('split','combine') OR counterpart_candidate_id IS NOT NULL)
);

CREATE INDEX candidate_decisions_candidate
    ON candidate_decisions (candidate_id, decided_at DESC);

-- The shadow-mode review: what C+ would have published this week.
CREATE INDEX candidate_decisions_shadow
    ON candidate_decisions (decided_at DESC)
    WHERE shadow;

-- The escalation rate, which is the metric the whole project is for.
CREATE INDEX candidate_decisions_action_day
    ON candidate_decisions (action, decided_at);

COMMENT ON TABLE candidate_decisions IS
  'Append-only audit of every decision, engine or admin, with the policy version in force '
  'and a required reason. May outlive erased content, holding the decision and reason but '
  'not the erased values.';
COMMENT ON COLUMN candidate_decisions.shadow IS
  'The engine evaluated a policy that is NOT enabled and recorded what it would have done. '
  'Never an act. Shadow mode says what a policy would publish, not how often it would be wrong.';

-- ----------------------------------------------------------------------------
-- ai_budget_days
--
-- A HARD DAILY CAP PER WORKSTREAM. Four workstreams, separately budgeted,
-- because one job with one budget over two populations is what made the
-- expensive half of the 2026-12-02 run invisible:
--
--   new_candidates     incoming searches. Highest priority
--   pending_backlog    the existing queue
--   published_quality  reviewing already-published profiles. LOWEST priority,
--                      because an approve verdict on a live row buys nothing
--   research           claim research, shared by the three above
--
-- THE CAP IS ENFORCED BY ONE STATEMENT:
--
--   UPDATE ai_budget_days
--      SET reserved_cents = reserved_cents + $3
--    WHERE workstream = $1 AND day = $2
--      AND reserved_cents + $3 <= cap_cents
--   RETURNING reserved_cents;
--
-- No row returned, no call. Eight workers each reading a balance and each
-- deciding there is room is the failure this prevents, and the precedent is
-- AnonymousGhostSlotRepository.claim, whose comment states the same reason:
-- "One statement, so two concurrent searches from the same address cannot both
-- succeed."
-- ----------------------------------------------------------------------------
CREATE TABLE ai_budget_days (
    workstream     TEXT NOT NULL,
    day            DATE NOT NULL,

    -- Written when the row is created, from configuration, and NOT read from
    -- configuration at reservation time. A cap that changed underneath a
    -- half-spent day would let a restart with a larger value spend the day
    -- twice, which is how the daily timer reset by deployment behaved.
    cap_cents      INT  NOT NULL,

    -- A BOUNDED MAXIMUM, not an estimate. Every term is capped by the request
    -- itself - max_tokens, max_uses on the tools - so the reservation cannot be
    -- exceeded. The unused remainder is released on settlement, so throughput
    -- is higher than cap/reserved in practice while the cap stays hard.
    reserved_cents INT  NOT NULL DEFAULT 0,
    settled_cents  INT  NOT NULL DEFAULT 0,

    PRIMARY KEY (workstream, day),

    CONSTRAINT ai_budget_day_workstream CHECK (workstream IN
      ('new_candidates','pending_backlog','published_quality','research')),
    CONSTRAINT ai_budget_day_cap_positive   CHECK (cap_cents >= 0),
    CONSTRAINT ai_budget_day_within_cap     CHECK (reserved_cents <= cap_cents),
    CONSTRAINT ai_budget_day_reserved_sane  CHECK (reserved_cents >= 0),
    CONSTRAINT ai_budget_day_settled_sane   CHECK (settled_cents  >= 0)
);

COMMENT ON TABLE ai_budget_days IS
  'Hard daily spend cap per workstream, enforced by a single conditional UPDATE. cap_cents '
  'is written once per day from configuration and not re-read, so a restart with a larger '
  'cap cannot respend a half-spent day.';

-- ----------------------------------------------------------------------------
-- ai_budget_reservations
--
-- RECOVERY IS DECIDED BY DISPATCH STATE, NOT BY A TIMEOUT.
--
-- An earlier draft released a crashed worker's reservation after a timeout
-- while settling a provider timeout at maximum. Those two rules contradict
-- each other: both cases are "we do not know whether the provider processed
-- it", and one of them assumed not billable.
--
-- The rule is: once a request may have reached the provider, assume it is
-- billable until established otherwise. dispatched_at is written immediately
-- BEFORE the request leaves, in its own committed transaction.
--
--   reserved, dispatched_at null        RELEASE. It never left
--   dispatched, outcome unknown         SETTLE AT MAXIMUM. It may be billed
--   dispatched, usage known             SETTLE AT ACTUAL
--   confirmed non-billable failure      RELEASE. Established, not assumed
--
-- The asymmetry is deliberate: releasing wrongly spends money that was not
-- budgeted, settling wrongly costs some throughput for a day, and only the
-- second is recoverable.
-- ----------------------------------------------------------------------------
CREATE TABLE ai_budget_reservations (
    id             BIGSERIAL PRIMARY KEY,
    workstream     TEXT NOT NULL,
    day            DATE NOT NULL DEFAULT current_date,

    reserved_cents INT NOT NULL,
    actual_cents   INT,

    -- THE FINGERPRINT OF THE OPERATION BEING RESERVED: the identity key or the
    -- research key, NEVER a combined one. A combined fingerprint over the
    -- candidate's state and the policy version was specified and removed,
    -- because an admin state change or a policy edit would then invalidate a
    -- paid identity call.
    fingerprint    TEXT NOT NULL,
    operation      TEXT NOT NULL,

    state          TEXT NOT NULL DEFAULT 'reserved',

    -- Written immediately before the request leaves, in its own committed
    -- transaction. Recovery turns entirely on whether this is set.
    dispatched_at  TIMESTAMPTZ,

    reserved_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    settled_at     TIMESTAMPTZ,

    -- For diagnosing a sweep: why recovery decided what it decided.
    recovery_note  TEXT,

    CONSTRAINT ai_budget_reservation_workstream CHECK (workstream IN
      ('new_candidates','pending_backlog','published_quality','research')),
    CONSTRAINT ai_budget_reservation_operation CHECK
      (operation IN ('identity','research')),
    CONSTRAINT ai_budget_state_known CHECK (state IN
      ('reserved','dispatched','settled','released','abandoned')),

    -- A dispatched or settled reservation has a dispatch time. A reserved one
    -- that is released must not: that is the whole basis on which it was
    -- released, and allowing the pair would make the recovery rule unprovable.
    CONSTRAINT ai_budget_dispatch_recorded CHECK
      (state NOT IN ('dispatched','settled') OR dispatched_at IS NOT NULL),
    CONSTRAINT ai_budget_released_never_dispatched CHECK
      (state <> 'released' OR dispatched_at IS NULL),
    CONSTRAINT ai_budget_settled_has_time CHECK
      (state NOT IN ('settled','released','abandoned') OR settled_at IS NOT NULL),
    CONSTRAINT ai_budget_reserved_positive CHECK (reserved_cents >= 0)
);

-- DUPLICATE SUBMISSION OF ONE OPERATION IS REFUSED BY THE DATABASE. Partial on
-- the live states, so a released or abandoned reservation does not block the
-- operation being legitimately retried later.
CREATE UNIQUE INDEX ai_budget_fingerprint ON ai_budget_reservations (fingerprint)
    WHERE state IN ('reserved','dispatched','settled');

-- The day's spend, and the recovery sweep.
CREATE INDEX ai_budget_day ON ai_budget_reservations (workstream, day);
CREATE INDEX ai_budget_recovery ON ai_budget_reservations (state, reserved_at)
    WHERE state IN ('reserved','dispatched');

COMMENT ON TABLE ai_budget_reservations IS
  'One row per metered operation. dispatched_at is written immediately before the request '
  'leaves, and recovery turns on it: never dispatched means release, dispatched with an '
  'unknown outcome means settle at the reserved maximum. Overcounting is the safe direction.';
COMMENT ON COLUMN ai_budget_reservations.fingerprint IS
  'The fingerprint of THIS operation - the identity key or the research key - never a '
  'combined one over candidate state and policy version.';
