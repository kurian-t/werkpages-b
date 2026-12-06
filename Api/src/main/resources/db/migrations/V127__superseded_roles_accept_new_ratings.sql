-- A SUPERSEDED EMPLOYMENT STILL ACCEPTS NEW RATINGS. IT ACCEPTS THEM ON ITS
-- SURVIVOR.
--
-- THE DISAGREEMENT THIS SETTLES
--
-- Rev 268's validation table says, of a selected role whose state is
-- 'rejected' or 'superseded': "refuse; offer the replacement where
-- superseded_by names one". Elsewhere the same document says a superseded
-- role's ratings are kept "yes, via the survivor". And career_history.rateable
-- is GENERATED ALWAYS AS (state = 'accepted'), which reads as a flat no.
--
-- Read together those say three different things, and the behaviour that
-- actually shipped was the first: a contributor who had just filled in a rating
-- form got "The employment you selected is no longer available. Choose again."
-- because a moderator had corrected a typo in the title while they were typing.
-- Their work was thrown away to protect a record that had not changed in any
-- way they cared about.
--
-- THE RULE, which is one rule and not three
--
--   A supersession replaces a RECORD, not an EMPLOYMENT. The superseded row and
--   its survivor are the same job; one of them is the current description of it.
--
-- From which everything follows:
--
--   * a NEW rating is attributed to the survivor. That is the current
--     description of the job, so it is the correct historical employment;
--   * EXISTING ratings stay exactly where they are. They were filed against the
--     record that was current then, and moving them would rewrite attribution
--     that nobody asked to have rewritten;
--   * the picker offers the survivor and not the superseded row, because
--     offering both would show one job twice - which is precisely the duplicate
--     a merge-driven supersession had just removed;
--   * a selection naming a superseded row is REDIRECTED, not refused. That id
--     arrives from a list the contributor loaded before the change, which is the
--     only way it can arrive, and it tells us which job they mean.
--
-- rateable IS LEFT ALONE, DELIBERATELY
--
-- It is not widened to include 'superseded', and that is not an oversight. It
-- describes ATTRIBUTION - which rows a rating may be recorded against - and
-- the answer for a superseded row really is no: no rating is ever newly
-- attributed to one. What changes is that a contributor SELECTING one is
-- served rather than turned away. Widening the column would also have meant
-- dropping and recreating a generated column on a shared table for a value no
-- query reads.
--
-- WHAT THIS MIGRATION ADDS
--
--   1. surviving_role(), the one definition of "which row does a rating land
--      on". The application needs it, the trigger below needs it, and two
--      implementations of a transitive walk is two places to get the cycle
--      guard wrong.
--   2. a trigger refusing an attribution to a role that is not rateable.
--
-- ADDITIVE: a function and a trigger. No column changes, no data changes.

-- ----------------------------------------------------------------------------
-- surviving_role
-- ----------------------------------------------------------------------------
--
-- Walks superseded_by to the end of the chain. A chain, not a single hop,
-- because a role superseded by a merge can later be superseded again by an
-- admin correcting the survivor, and a single hop would hand back a row that is
-- itself no longer current.
--
-- THE DEPTH CAP IS NOT DECORATION. career_superseded_points enforces that
-- state = 'superseded' exactly when superseded_by is set; nothing enforces that
-- the graph is acyclic, and A -> B -> A is reachable by two separate admin
-- actions each of which looks correct on its own. Without the cap this function
-- would spin for ever inside a transaction holding row locks.
CREATE OR REPLACE FUNCTION surviving_role(p_role_id BIGINT)
RETURNS BIGINT
LANGUAGE plpgsql STABLE AS $$
DECLARE
    v_current BIGINT := p_role_id;
    v_next    BIGINT;
    v_hops    INT := 0;
BEGIN
    IF p_role_id IS NULL THEN RETURN NULL; END IF;

    LOOP
        SELECT superseded_by INTO v_next
          FROM career_history
         WHERE id = v_current;

        -- No such row, or the end of the chain. Either way this is the answer.
        IF NOT FOUND OR v_next IS NULL THEN
            RETURN v_current;
        END IF;

        v_hops := v_hops + 1;
        IF v_hops > 16 THEN
            -- Refusing beats returning a guess. A cycle here means two
            -- supersessions disagree about which row is current, and attributing
            -- somebody's rating to whichever one the walk happened to stop on
            -- would bury that.
            RAISE EXCEPTION
              'surviving_role(%): supersession chain longer than 16 hops, which means it has a '
              'cycle. Attribution refused rather than guessed.', p_role_id;
        END IF;

        v_current := v_next;
    END LOOP;
END $$;

COMMENT ON FUNCTION surviving_role(BIGINT) IS
  'The row a NEW rating for this employment is attributed to: the end of the superseded_by '
  'chain. Returns the input when it is not superseded. Raises on a cycle rather than guessing.';

-- ----------------------------------------------------------------------------
-- The attribution guard
-- ----------------------------------------------------------------------------
--
-- role_claims.resolved_role_id is what analytics and publication read, so it is
-- the one column that decides whose employment a rating is about.
--
-- WHY A TRIGGER AND NOT A CHECK
--
-- A CHECK would be evaluated against every existing row when it was added, and
-- it would be re-evaluated on every later UPDATE of the row for any reason. Both
-- are wrong here. A claim resolved years ago against a role that was superseded
-- afterwards is CORRECT - that is the "existing rating attribution" the rule
-- above preserves - and a CHECK would refuse to let anybody withdraw it, flag
-- it or touch it again.
--
-- So: BEFORE INSERT OR UPDATE OF resolved_role_id, and only when the value
-- actually changes. It guards the ACT of attributing, not the row's continued
-- existence.
CREATE OR REPLACE FUNCTION refuse_unrateable_attribution()
RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    v_state     TEXT;
    v_survivor  BIGINT;
BEGIN
    IF NEW.resolved_role_id IS NULL THEN RETURN NEW; END IF;

    SELECT state INTO v_state FROM career_history WHERE id = NEW.resolved_role_id;
    IF NOT FOUND THEN
        -- The foreign key will say this more precisely in a moment. Returning
        -- lets it, rather than producing a second message about the same fault.
        RETURN NEW;
    END IF;

    IF v_state IN ('proposed', 'accepted') THEN
        RETURN NEW;
    END IF;

    v_survivor := surviving_role(NEW.resolved_role_id);

    RAISE EXCEPTION
      'role_claims.resolved_role_id = % names a career_history row in state ''%'', which no new '
      'rating may be attributed to. %',
      NEW.resolved_role_id, v_state,
      CASE
        WHEN v_survivor IS DISTINCT FROM NEW.resolved_role_id
          THEN 'Use surviving_role(' || NEW.resolved_role_id || ') = ' || v_survivor ||
               ', which is the current record of the same employment.'
        ELSE 'This employment has no replacement, so there is nothing to attribute to.'
      END
      USING ERRCODE = 'check_violation';
END $$;

-- TWO TRIGGERS, NOT ONE, and the reason is a creation-time error rather than a
-- preference: a WHEN clause on a trigger declared FOR INSERT OR UPDATE may not
-- reference OLD, because OLD does not exist on an insert. The UPDATE half needs
-- OLD to say "only when the value actually changes", so the two events get their
-- own trigger and share the one function.
CREATE TRIGGER role_claims_attribution_is_rateable_ins
    BEFORE INSERT ON role_claims
    FOR EACH ROW
    WHEN (NEW.resolved_role_id IS NOT NULL)
    EXECUTE FUNCTION refuse_unrateable_attribution();

CREATE TRIGGER role_claims_attribution_is_rateable_upd
    BEFORE UPDATE OF resolved_role_id ON role_claims
    FOR EACH ROW
    WHEN (NEW.resolved_role_id IS NOT NULL
          AND NEW.resolved_role_id IS DISTINCT FROM OLD.resolved_role_id)
    EXECUTE FUNCTION refuse_unrateable_attribution();

COMMENT ON FUNCTION refuse_unrateable_attribution() IS
  'Refuses attributing a rating to a rejected or superseded employment, naming surviving_role() '
  'in the message. Fires only when resolved_role_id changes, so a claim resolved before a later '
  'supersession keeps its attribution and stays editable.';

-- ----------------------------------------------------------------------------
-- A REDIRECTION WITH NOBODY DECIDING IT
-- ----------------------------------------------------------------------------
--
-- claim_selection_is_honoured_or_canonicalized already allows a claim to resolve
-- to a role other than the one selected, provided it says so:
--
--   resolved_role_id = selected_role_id  OR  canonicalized_at IS NOT NULL
--
-- which is exactly the mechanism this redirection needs. The obstacle was the
-- completeness constraint beside it, which required canonicalized_BY as well:
--
--   (canonicalized_at IS NULL) = (canonicalized_by IS NULL)
--
-- That was written for a merge, where an administrator is doing it and must be
-- named. A supersession redirect has no administrator - the platform resolved a
-- stale selection to the current record of the same job, with nobody deciding
-- anything - and there is no user id to put there. The claim may well be
-- anonymous, so the contributor's own id is not available either, and inventing
-- an actor would be worse than recording none: it would attribute an automatic
-- redirection to a person who never made it.
--
-- record_claim_resolution() already says this in as many words about the event
-- row it writes: "A null actor is not a gap in the record, it is the record: the
-- platform resolved this with nobody deciding." This makes the claim table agree
-- with the audit table it feeds.
--
-- So: at and from stay both-or-neither, and by becomes optional - settable only
-- when a canonicalization actually happened. A RELAXATION, so no existing row
-- can violate it.
ALTER TABLE role_claims DROP CONSTRAINT claim_canonicalization_is_complete;
ALTER TABLE role_claims
  ADD CONSTRAINT claim_canonicalization_is_complete
    CHECK ((canonicalized_at IS NULL) = (canonicalized_from IS NULL)
       AND (canonicalized_by IS NULL OR canonicalized_at IS NOT NULL));

COMMENT ON COLUMN role_claims.canonicalized_by IS
  'The administrator who redirected this claim, or NULL when the platform did it: a stale '
  'selection resolved to surviving_role() of the same employment. Null is the record, not a gap.';
