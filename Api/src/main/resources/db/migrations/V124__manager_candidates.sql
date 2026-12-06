-- ============================================================================
-- V124  MANAGER CANDIDATES
--
-- Phase 2 of the manager-discovery pipeline: the thing an observation is NOT.
--
-- A candidate is a person the observations appear to describe. It is not a
-- manager: it publishes nothing, renders nothing, carries no ratings and is
-- invisible to every public surface. That separation is the whole architecture,
-- and it is what lets the pipeline change its mind about who somebody is
-- without ever having asserted it in public.
--
-- SECTION 21 AND WHY THIS IS NOT A READ MODEL
--
-- manager_candidates is a SOURCE OF TRUTH table, not a denormalised projection
-- of anything. It holds decisions and state that exist nowhere else, so the
-- read-table obligations in CLAUDE.md section 21 - a rebuild utility, a
-- reconciliation routine - do not apply: there is no source to rebuild it from.
-- The admin queue counts are ordinary queries against it, and no view is
-- created here or anywhere in this pipeline.
--
-- FOUR VERSIONS, NOT ONE, AND THIS IS THE CORRECTION THAT SAVES THE MONEY
--
--   revision                any change at all, state included. Optimistic
--                           concurrency only. Invalidates nothing paid for
--   resolution_fingerprint  the observation set or its normalised fields
--                           changed. Invalidates the IDENTITY call
--   research claim key      a claim's subject changed or its window expired.
--                           Invalidates THAT research call (V125)
--   policy_version          the publication policy changed. Invalidates the
--                           free deterministic eligibility check only
--
-- A single combined fingerprint was specified and then removed, because it made
-- an admin state change or a policy edit invalidate a paid identity call, which
-- is the exact cost the fingerprint existed to prevent.
-- ============================================================================

CREATE TABLE manager_candidates (
    id             BIGSERIAL PRIMARY KEY,

    -- OPTIMISTIC CONCURRENCY, and it earns its keep at publication rather than
    -- in the cache. A decision is computed against revision = N and applied
    -- WHERE revision = N; zero rows updated means the candidate moved
    -- underneath it and the decision is DISCARDED rather than retried blindly.
    -- With eight concurrent workers, two of them publishing one candidate is
    -- ordinary, not exotic.
    revision       INT NOT NULL DEFAULT 1,

    -- Chosen value, source and chosen_because PER FIELD, so a published profile
    -- can say which observation each value came from and why that one won.
    --   {"name": {"value": "...", "source": "observation:123", "because": "..."}}
    fields         JSONB NOT NULL,

    -- identity | employment | title | duplicate | intent, each high/medium/low.
    -- Five, not one, because "is this a real person" and "does this duplicate a
    -- live profile" are different questions with different consequences, and a
    -- single number cannot gate them separately.
    confidences    JSONB NOT NULL DEFAULT '{}'::jsonb,

    state          TEXT NOT NULL DEFAULT 'awaiting_resolution',

    -- ASSOCIATION, NOT A MERGE. Points at a live manager this candidate turned
    -- out to be about, and closes the candidate. ManagerMergeService is NOT
    -- called: a candidate is not a manager row, so there is nothing to merge,
    -- and invoking the merge would move ratings under
    -- reviews_claim_is_the_managers (DEFERRABLE INITIALLY IMMEDIATE) for an
    -- operation that needed no writes to managers at all.
    existing_manager_id BIGINT REFERENCES managers(id) ON DELETE SET NULL,

    -- Set when this candidate was published, through AdminService.applyApproval
    -- and no other path.
    manager_id     BIGINT REFERENCES managers(id) ON DELETE SET NULL,

    -- The publication policy in force when this was resolved. Recorded rather
    -- than assumed, so changing the policy later does not retroactively
    -- relabel why something was published.
    policy_version INT,

    -- HOW MANY DISTINCT SESSIONS CONTRIBUTED, and what it may be used for is
    -- narrower than it looks. It ranks spelling variants and sets research
    -- priority. It is EXCLUDED from the identity confidence the publication
    -- gate reads, because the token is per-tab: somebody can clear
    -- sessionStorage and resubmit a fabricated identity ten times, and if
    -- repetition fed the gating confidence that would be a path to publication.
    -- The exclusion is a property of the engine, not an instruction to a model.
    distinct_sessions INT NOT NULL DEFAULT 1,

    -- Invalidates the identity call and nothing else.
    resolution_fingerprint TEXT,

    -- LINEAGE. The pattern managers.merged_into already uses (V62, "manager
    -- merge keeps rows"), reused deliberately rather than inventing a second
    -- idiom for the same shape.
    combined_into_candidate_id BIGINT REFERENCES manager_candidates(id) ON DELETE SET NULL,
    split_from_candidate_id    BIGINT REFERENCES manager_candidates(id) ON DELETE SET NULL,

    -- WHO LOCKED IT. An admin who has acted on a candidate is never quietly
    -- overridden by the pipeline: an engine write against a locked candidate is
    -- refused, and only an admin unlocks it.
    locked_by_user_id UUID REFERENCES users(id) ON DELETE SET NULL,
    locked_at         TIMESTAMPTZ,
    locked_action     TEXT,

    -- Policy expiry. Reached by time alone, publishes nothing, merges nothing.
    -- This is the state the 95 held rows in production lack: nothing moves them
    -- and nothing ends them, so they sit in pending_approval indefinitely.
    expires_at     TIMESTAMPTZ,

    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),

    -- THE TEN STATES.
    --
    -- awaiting_evidence vs needs_admin_review vs admin_locked is the
    -- distinction between waiting for INFORMATION, waiting for a PERSON, and a
    -- person having DECIDED. An earlier draft had two states and contradicted
    -- itself: it said new observations return a candidate from
    -- needs_admin_review to awaiting_evidence and also that needs_admin_review
    -- is terminal for the engine. Both cannot hold.
    CONSTRAINT candidate_state_known CHECK (state IN
      ('awaiting_resolution','awaiting_evidence','eligible_for_publication',
       'needs_admin_review','admin_locked','approved','resolved_against_existing',
       'combined','dismissed','expired')),

    -- A published candidate names its manager; an associated one names the
    -- existing row. These two constraints are what make a partial publication
    -- impossible: a candidate marked approved with no manager, or a manager
    -- created with no candidate state change, cannot both exist and be valid.
    CONSTRAINT candidate_approved_has_manager CHECK
      (state <> 'approved' OR manager_id IS NOT NULL),
    CONSTRAINT candidate_resolved_has_existing CHECK
      (state <> 'resolved_against_existing' OR existing_manager_id IS NOT NULL),
    CONSTRAINT candidate_combined_has_survivor CHECK
      (state <> 'combined' OR combined_into_candidate_id IS NOT NULL),

    -- The lock and its owner are one fact. Either both or neither, so "locked
    -- by nobody" and "owned but not locked" are unrepresentable rather than
    -- merely discouraged.
    CONSTRAINT candidate_lock_pairs CHECK
      ((state = 'admin_locked') = (locked_by_user_id IS NOT NULL)),

    -- A candidate cannot be its own ancestor in either direction.
    CONSTRAINT candidate_combine_is_another_row CHECK
      (combined_into_candidate_id IS NULL OR combined_into_candidate_id <> id),
    CONSTRAINT candidate_split_is_another_row CHECK
      (split_from_candidate_id IS NULL OR split_from_candidate_id <> id)
);

-- The admin "needs you" queue, and the engine's own work queue, are both a
-- state scan in arrival order.
CREATE INDEX manager_candidates_state ON manager_candidates (state, created_at);

-- Expiry sweep.
CREATE INDEX manager_candidates_expiry ON manager_candidates (expires_at)
    WHERE expires_at IS NOT NULL;

-- Association and publication lookups from the manager side.
CREATE INDEX manager_candidates_existing ON manager_candidates (existing_manager_id)
    WHERE existing_manager_id IS NOT NULL;
CREATE INDEX manager_candidates_manager ON manager_candidates (manager_id)
    WHERE manager_id IS NOT NULL;

-- AT MOST ONE CANDIDATE PER PUBLISHED MANAGER, which is half of what makes
-- publication idempotent. Two workers racing to publish one candidate are
-- stopped by the revision guard; two candidates racing to publish AS one
-- manager are stopped here, in the database, where no amount of application
-- concurrency can get around it.
CREATE UNIQUE INDEX manager_candidates_one_per_manager ON manager_candidates (manager_id)
    WHERE manager_id IS NOT NULL;

-- RETRIEVAL. Generous by design: several weak signals, any one of which pulls a
-- candidate into consideration. These expression indexes exist so the retrieval
-- query is an index scan rather than a sequential read of every open candidate.
CREATE INDEX manager_candidates_retrieval_name
    ON manager_candidates ((lower(fields #>> '{name,value}')))
    WHERE state IN ('awaiting_resolution','awaiting_evidence','eligible_for_publication',
                    'needs_admin_review');
CREATE INDEX manager_candidates_retrieval_company
    ON manager_candidates ((lower(fields #>> '{company,value}')))
    WHERE state IN ('awaiting_resolution','awaiting_evidence','eligible_for_publication',
                    'needs_admin_review');

COMMENT ON TABLE manager_candidates IS
  'A person the search observations appear to describe. NOT a manager: publishes nothing, '
  'renders no tile, carries no ratings. A source-of-truth table, not a read model, so '
  'section 21 rebuild and reconciliation obligations do not apply.';
COMMENT ON COLUMN manager_candidates.distinct_sessions IS
  'Ranks spelling variants and sets research priority ONLY. Deliberately excluded from the '
  'identity confidence the publication gate reads: the token is per-tab, so repetition is '
  'gameable with fresh tokens and must not be a path to publication.';
COMMENT ON COLUMN manager_candidates.revision IS
  'Optimistic concurrency. A decision computed at revision N applies WHERE revision = N; '
  'zero rows means the candidate moved and the decision is discarded, not retried.';
COMMENT ON COLUMN manager_candidates.existing_manager_id IS
  'Association, never a merge. ManagerMergeService is not called: a candidate holds no '
  'ratings, so there is nothing to merge and nothing to risk under '
  'reviews_claim_is_the_managers.';

-- ----------------------------------------------------------------------------
-- candidate_observations
--
-- WHICH OBSERVATIONS BUILT A CANDIDATE, and specifically NOT what they said.
--
-- This is the row that outlives the 7-day payload. After expiry you can see how
-- many observations built a candidate, which fields each bore on, what kind of
-- event each was and when it arrived. You cannot see the name, company or title
-- variants, because those are gone. That is the stated trade.
-- ----------------------------------------------------------------------------
CREATE TABLE candidate_observations (
    -- SURROGATE KEY, because observation_id is nullable. A composite primary
    -- key over (candidate_id, observation_id) was specified first, which
    -- PostgreSQL would have made NOT NULL - and then the membership row could
    -- not outlive the observation it refers to, which is its entire purpose.
    id             BIGSERIAL PRIMARY KEY,

    candidate_id   BIGINT NOT NULL REFERENCES manager_candidates(id) ON DELETE CASCADE,

    -- NO FOREIGN KEY, deliberately. The observation is deleted at 7 days and
    -- this row stays. A FK with ON DELETE SET NULL would also work and would
    -- cost a trigger-time lookup on every retention delete; the sweep is large
    -- and periodic, so the id is kept as a plain value and read defensively.
    observation_id BIGINT,

    observed_kind  TEXT NOT NULL,

    -- WHICH FIELDS IT BORE ON, NOT THEIR VALUES. 'name', 'company', 'title',
    -- 'country', 'state'. This is the structure that survives expiry.
    fields_borne   TEXT[] NOT NULL DEFAULT '{}',

    -- Carried onto this row so arrival order survives the observation.
    observed_at    TIMESTAMPTZ NOT NULL,
    contributed_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    -- The episode and the search attempt, copied for the same reason: a
    -- manager_selected event must be matchable to the subject of its own
    -- attempt after the observations themselves have expired.
    episode_token     UUID,
    search_attempt_id UUID,

    CONSTRAINT candidate_observation_kind CHECK (observed_kind IN
      ('snapshot','search_submitted','company_selected','manager_selected','rating_started'))
);

-- One observation contributes to one candidate once. Partial, because a row
-- whose observation has expired has a null id and several of those are fine.
CREATE UNIQUE INDEX candidate_observations_pair
    ON candidate_observations (candidate_id, observation_id)
    WHERE observation_id IS NOT NULL;

CREATE INDEX candidate_observations_candidate
    ON candidate_observations (candidate_id, observed_at);

-- Finding the candidate an arriving observation already belongs to.
CREATE INDEX candidate_observations_observation
    ON candidate_observations (observation_id)
    WHERE observation_id IS NOT NULL;

CREATE INDEX candidate_observations_attempt
    ON candidate_observations (search_attempt_id)
    WHERE search_attempt_id IS NOT NULL;

COMMENT ON TABLE candidate_observations IS
  'Membership: which observations built a candidate, which fields each bore on, and when. '
  'Deliberately NOT their values. Outlives the 7-day payload, which is why observation_id '
  'is nullable and carries no foreign key.';
