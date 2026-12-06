-- ============================================================================
-- V123  SEARCH OBSERVATIONS AND IDENTITY SUPPRESSION
--
-- Phase 1 of the manager-discovery pipeline. Two tables and nothing else: a
-- short-lived working buffer of what people typed, and the list of identities
-- the pipeline must never reconstruct.
--
-- WHY A SEPARATE TABLE RATHER THAN MORE COLUMNS ON managers
--
-- The anonymous search capture currently writes a pending `managers` row about
-- 1.5 seconds after somebody stops typing. That is the architectural error the
-- whole pipeline exists to correct: an observation of what somebody typed is
-- not a manager, and storing it as one conflated four separate concepts.
--
--   observation  what somebody typed, at a moment
--   session      the observations of one sitting
--   candidate    a person the observations appear to describe
--   manager      a row this product publishes
--
-- 780 of ~810 manager submissions in the 30 days to 2026-12-02 came through
-- that capture, and 132 of them were sitting in the moderation queue: about 76
-- were keystrokes of a name being corrected and 37 were duplicates. Keeping an
-- observation as an observation is what lets code tell those apart.
--
-- RETENTION IS 7 DAYS AND THAT IS A PRIVACY POSITION, NOT A DEFAULT.
--
-- `payload` holds what an anonymous visitor typed about a named third party.
-- Today's capture keeps that forever, as a pending row, one per keystroke
-- pause. This table is a working buffer: MaintenanceSweep deletes rows past the
-- window, the membership rows in candidate_observations (V124) outlive them,
-- and what survives is structure rather than strings. The trade is stated in
-- the specification: a shorter window buys privacy at the cost of forensic
-- reversibility, and after day 7 you can see how many observations built a
-- candidate and which fields each bore on, but not what any of them said.
--
-- NOTHING HERE IS PUBLIC. No observation renders a tile, which is CLAUDE.md
-- section 41's invariant, and it holds trivially because an observation is not
-- a manager and no public query reads this table.
-- ============================================================================

-- ----------------------------------------------------------------------------
-- search_observations
-- ----------------------------------------------------------------------------
CREATE TABLE search_observations (
    id             BIGSERIAL PRIMARY KEY,

    -- NULLABLE, and that is load bearing. sessionStorage is unavailable in a
    -- private window and can be blocked outright, and the search path's
    -- contract is to be invisible and never to refuse. A tokenless observation
    -- is recorded and simply clusters with nothing.
    episode_token  UUID,

    -- WHAT KIND OF EVENT THIS WAS, which decides what may be concluded from it.
    --
    --   snapshot          a pause in typing. Says nothing was asserted
    --   search_submitted  they pressed search. A real lead, and NEVER dismissed
    --   company_selected  an employer was chosen from autocomplete, so it
    --                     resolves to a companies row rather than being typed
    --   manager_selected  they found somebody and clicked through. Resolves ONE
    --                     search subject, never the whole session
    --   rating_started    they began writing a rating, which is the strongest
    --                     statement of intent short of submitting one
    kind           TEXT NOT NULL,

    -- Verbatim form state. The only column that holds strings about a third
    -- party, and the only one the retention sweep deletes.
    payload        JSONB NOT NULL,

    -- Set ONLY when the employer was resolved from autocomplete. A typed
    -- employer is a string; a selected one is a fact about this database, and
    -- the publication policy distinguishes them.
    company_id     BIGINT REFERENCES companies(id) ON DELETE SET NULL,

    -- Set when the observation came from a signed-in session. Most do not.
    user_id        UUID REFERENCES users(id) ON DELETE SET NULL,

    -- Pairs this observation with the legacy pending `managers` row written by
    -- the SAME request, for pairwise dual-write reconciliation during the
    -- transition. Counting the two sides cannot work: the streams are
    -- deliberately not equivalent, because this one also records explicit
    -- searches, company selections and manager selections, and a missing
    -- observation plus a duplicate write cancel out in a count and read as zero
    -- drift. The risk being guarded is that today's bug is noisy while the new
    -- failure mode is silence.
    correlation_id    UUID,

    -- Identifies ONE search operation, distinct from episode_token, which
    -- groups a whole sitting. manager_selected correlates to this, never to
    -- retrieval-set membership: a visitor who searches A, then B, then finds C
    -- has told us about three people and resolved one, and a rule scoped to the
    -- session rather than the subject would close all three.
    search_attempt_id UUID,

    -- Which existing manager was chosen, when kind = 'manager_selected'.
    selected_manager_id BIGINT REFERENCES managers(id) ON DELETE SET NULL,

    observed_at    TIMESTAMPTZ NOT NULL DEFAULT now(),

    -- WHETHER THE PIPELINE HAS LOOKED AT THIS YET, and it holds nothing about the
    -- person: a timestamp saying "considered", nothing more.
    --
    -- It exists because the work queue reads unprocessed observations OLDEST
    -- FIRST, and an observation the gate refuses produces no candidate and so no
    -- membership row. Without a marker those rows stay unprocessed, sort to the
    -- front of every batch, and starve the queue for the seven days until
    -- retention removes them - so a handful of suppressed searches would stop the
    -- pipeline seeing anything new. Re-running the gate on them every two minutes
    -- for a week is the lesser half of that cost.
    processed_at   TIMESTAMPTZ,

    CONSTRAINT search_observation_kind CHECK (kind IN
      ('snapshot','search_submitted','company_selected','manager_selected','rating_started')),

    -- A selection names what was selected, or it is not a selection. Without
    -- this the event cannot resolve anything and is indistinguishable from a
    -- snapshot that happens to be labelled differently.
    CONSTRAINT search_observation_selection_names_manager CHECK
      (kind <> 'manager_selected' OR selected_manager_id IS NOT NULL)
);

-- Session assembly reads a token's observations in arrival order.
CREATE INDEX search_observations_episode ON search_observations (episode_token, observed_at);

-- The retention sweep reads the oldest rows and nothing else.
CREATE INDEX search_observations_sweep ON search_observations (observed_at);

-- The work queue: unprocessed rows, oldest first. Partial, so it indexes only the
-- tail the pipeline has not reached rather than every row ever recorded.
CREATE INDEX search_observations_unprocessed ON search_observations (observed_at)
    WHERE processed_at IS NULL;

-- One search operation's observations, for matching a selection to its subject.
CREATE INDEX search_observations_attempt ON search_observations (search_attempt_id)
    WHERE search_attempt_id IS NOT NULL;

-- Dual-write reconciliation, pairwise.
CREATE INDEX search_observations_correlation ON search_observations (correlation_id)
    WHERE correlation_id IS NOT NULL;

COMMENT ON TABLE search_observations IS
  'Short-lived buffer of what visitors typed while searching. NOT managers, NOT public, '
  'payload deleted after 7 days by MaintenanceSweep. An observation renders no tile.';
COMMENT ON COLUMN search_observations.payload IS
  'Verbatim form state. The only column holding third-party strings and the only one the '
  'retention sweep removes; candidate_observations membership rows outlive it.';
COMMENT ON COLUMN search_observations.search_attempt_id IS
  'ONE search operation. A manager_selected event resolves only the subject of its own '
  'attempt, never every candidate in the session.';

-- ----------------------------------------------------------------------------
-- managers.capture_correlation_id
--
-- THE OTHER HALF OF PAIRWISE RECONCILIATION. The legacy capture keeps writing a
-- pending manager row alongside the observation, by design, until a stated
-- period at zero drift. Reconciling the two by COUNT cannot work: the streams
-- are deliberately not equivalent, and a missing observation plus a duplicate
-- write cancel out in a count and read as zero drift.
--
-- So the one request that produces both writes the same id on both sides, and
-- reconciliation looks for unpaired records rather than unequal totals.
--
-- NULLABLE WITH NO DEFAULT, which is what makes it safe on a shared table: RMM
-- INSERT statements that omit it keep working unchanged, and every row written
-- before this migration simply has none. Section 10's "generally safe" list,
-- exactly.
-- ----------------------------------------------------------------------------
ALTER TABLE managers
  ADD COLUMN capture_correlation_id UUID;

CREATE INDEX managers_capture_correlation ON managers (capture_correlation_id)
  WHERE capture_correlation_id IS NOT NULL;

COMMENT ON COLUMN managers.capture_correlation_id IS
  'Pairs a legacy capture row with the search_observation written by the same request, for '
  'pairwise dual-write reconciliation. Counting the two streams cannot detect drift because a '
  'missing observation and a duplicate write cancel out.';

-- ----------------------------------------------------------------------------
-- identity_suppressions
--
-- THE RECREATION RISK, WHICH IS NOVEL TO THIS DESIGN AND HAS THE MOST LEGAL
-- WEIGHT IN IT.
--
-- A pipeline that reconstructs people from searches can rebuild a profile
-- somebody asked to have removed, out of searches made AFTER the removal. No
-- amount of filtering at publication fixes that, because the candidate itself
-- is a record of the person. So this list is consulted at RETRIEVAL: a
-- suppressed identity never becomes a candidate at all.
--
-- KEYED ON NORMALISED NAME PLUS EMPLOYER, NOT A MANAGER ID. The removed row may
-- no longer exist to point at, and that is precisely the case this has to catch.
-- ----------------------------------------------------------------------------
CREATE TABLE identity_suppressions (
    id                 BIGSERIAL PRIMARY KEY,

    -- Normalised by the application the same way the pipeline normalises an
    -- observation: lower, unaccented, whitespace collapsed. Stored normalised
    -- so the retrieval check is an index lookup rather than a function call per
    -- candidate.
    normalized_name    TEXT NOT NULL,

    -- NULL suppresses the name at ANY employer, which is what a removal request
    -- from a person usually means. A value suppresses one employment only.
    normalized_company TEXT,

    -- removal_request : they asked to be removed
    -- disputed        : they contest the facts, and automatic publication stops
    --                   while that stands
    -- blocked         : an operational block, e.g. abuse
    reason             TEXT NOT NULL,

    note               TEXT,
    created_by         UUID REFERENCES users(id) ON DELETE SET NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT identity_suppression_reason CHECK
      (reason IN ('removal_request','disputed','blocked'))
);

-- COALESCE in the key so the any-employer row and a specific employment cannot
-- both be inserted twice. Two rows for one subject would mean two answers to
-- "is this suppressed", and the one that mattered might be the one not read.
CREATE UNIQUE INDEX identity_suppressions_subject
    ON identity_suppressions (normalized_name, COALESCE(normalized_company, ''));

-- Retrieval asks "is this name suppressed anywhere", so the name alone leads.
CREATE INDEX identity_suppressions_name ON identity_suppressions (normalized_name);

COMMENT ON TABLE identity_suppressions IS
  'Identities the discovery pipeline must never reconstruct. Consulted at RETRIEVAL so a '
  'suppressed person never becomes a candidate, not filtered at publication. Keyed on '
  'normalised name and employer because the removed manager row may no longer exist.';
