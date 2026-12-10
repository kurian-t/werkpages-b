-- ============================================================================
-- V135: a candidate can hold more than one role, and an admin can see every one
--       of them before approving anything.
-- ============================================================================
--
-- WHY THIS EXISTS, in the words it was asked in:
--
--   "Can a consolidated view contain a career trajectory in it? What if part of consolidating the
--    manager meant recognizing two separate roles, both of which could belong to the manager? On
--    the admin panel I would need a way to remove a role or edit which role came before the last.
--    Basically I don't want surprises once I approve."
--
-- The surprise was real and worse than the question supposed. A candidate held exactly ONE
-- company and ONE title. When searches disagreed about the employer that did not become two
-- roles, it became `variants: 2` on the company field with a conflict flag, and the only tool was
-- Split, which breaks one person into two candidates. And publishAs called managers.createPending
-- with that single title and company and then approved it, writing NO career_history rows at all.
-- So whatever the pipeline had learned about a second role was discarded the moment anybody
-- pressed Publish.
--
-- A ROLE IS A GROUP OF SEARCHES, NOT A SEARCH. "There may be many searches for each different
-- role." So a role is keyed on the normalised employer and title, and the searches that bear it
-- hang underneath it. That is also why the uniqueness constraint below is on the normalised pair
-- rather than on an id: two spellings of one employer must land on one role.
--
-- DATES ARE NOT IN THE SEARCHES. "Search does not ever add dates - so AI would need to surface
-- whatever it can within its constraints. But if it can't surface any dates, then a human has to
-- make a call." Hence date_source: a date is either unknown, something research found with
-- evidence behind it, or something a person decided. Those are three different kinds of claim and
-- collapsing them would let an inferred date read as a stated one.

CREATE TABLE candidate_roles (
    id           BIGSERIAL PRIMARY KEY,
    candidate_id BIGINT NOT NULL REFERENCES manager_candidates(id) ON DELETE CASCADE,

    company TEXT NOT NULL,
    -- NULLABLE, and deliberately. Most people's job titles are not written down anywhere this
    -- product may read, and refusing a role for want of one was the commonest reason a genuine
    -- candidate sat in the queue for ever. V133 made the same decision for managers.title.
    title   TEXT,

    -- THE GROUPING KEY. Generated rather than written by the caller, so every writer groups the
    -- same way: a role assembled by the engine and a role an admin corrected must collide.
    normalised_company TEXT GENERATED ALWAYS AS
        (lower(btrim(regexp_replace(company, '\s+', ' ', 'g')))) STORED,
    normalised_title   TEXT GENERATED ALWAYS AS
        (lower(btrim(regexp_replace(coalesce(title, ''), '\s+', ' ', 'g')))) STORED,

    start_date DATE,
    end_date   DATE,

    -- WHERE EACH DATE CAME FROM. 'unknown' is the honest default and the ordinary case.
    date_source TEXT NOT NULL DEFAULT 'unknown',

    -- WHICH CAME BEFORE WHICH. Ordered by the admin, because nothing in a search says. Lower is
    -- earlier. Not unique: reordering a list by rewriting one row at a time passes through
    -- duplicate positions, and a constraint that forbids the intermediate state forbids the move.
    ordinal INT NOT NULL DEFAULT 0,

    -- proposed: the pipeline assembled it and nobody has looked.
    -- accepted: an admin has said this role is real; THESE are what publication writes.
    -- removed:  an admin has said it is not. Kept rather than deleted, so re-assembling the same
    --           searches tomorrow does not quietly resurrect it.
    state TEXT NOT NULL DEFAULT 'proposed',

    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT candidate_role_state CHECK (state IN ('proposed', 'accepted', 'removed')),
    CONSTRAINT candidate_role_date_source CHECK (date_source IN ('unknown', 'evidence', 'admin')),
    -- A period that ends before it starts is not a period. Both null is fine and usual.
    CONSTRAINT candidate_role_period CHECK (
        start_date IS NULL OR end_date IS NULL OR end_date >= start_date),
    -- A date that came from nowhere must not claim a source, and a date with a source must exist.
    CONSTRAINT candidate_role_dates_have_a_source CHECK (
        (start_date IS NULL AND end_date IS NULL) = (date_source = 'unknown'))
);

-- ONE ROLE PER EMPLOYER AND TITLE. The whole point of a role being a group: the fifth search for
-- the same job joins the role it already made rather than making a sixth of them.
CREATE UNIQUE INDEX candidate_roles_one_per_job
    ON candidate_roles (candidate_id, normalised_company, normalised_title);

-- The card reads every role of one candidate, in order, on every draw.
CREATE INDEX candidate_roles_by_candidate ON candidate_roles (candidate_id, ordinal, id);

-- ── which searches bear on which role ───────────────────────────────────────
--
-- "There may be many searches for each different role", so the card hangs each search under the
-- role it supports. A plain column on candidate_observations would have been simpler and wrong:
-- one search can name an employer and a title that support one role while its name field supports
-- the candidate as a whole, and a later correction can move a role without the searches changing.
--
-- NO FOREIGN KEY TO search_observations, for the same reason candidate_observations has none: the
-- observation is deleted at seven days and this row outlives it.
CREATE TABLE candidate_role_observations (
    role_id        BIGINT NOT NULL REFERENCES candidate_roles(id) ON DELETE CASCADE,
    membership_id  BIGINT NOT NULL REFERENCES candidate_observations(id) ON DELETE CASCADE,
    PRIMARY KEY (role_id, membership_id)
);

CREATE INDEX candidate_role_observations_membership
    ON candidate_role_observations (membership_id);

-- ── keeping updated_at honest ───────────────────────────────────────────────
CREATE OR REPLACE FUNCTION touch_candidate_role() RETURNS trigger AS $$
BEGIN
    NEW.updated_at := now();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER candidate_roles_touch
    BEFORE UPDATE ON candidate_roles
    FOR EACH ROW EXECUTE FUNCTION touch_candidate_role();

COMMENT ON TABLE candidate_roles IS
    'The employments a candidate appears to have held, one row per employer and title, assembled '
    'from the searches that mention them and editable by an admin before publication. Publication '
    'writes the accepted rows into career_history in the same transaction as the manager, so what '
    'the admin queue showed is what approval publishes.';
