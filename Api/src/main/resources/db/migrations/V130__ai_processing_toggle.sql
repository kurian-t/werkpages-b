-- V130: the "AI processing" switch, and who last threw it.
--
-- WHY A ROW AND NOT A FLAG.
--
-- Every other DISCOVERY_* switch is an environment variable read at boot. That is right for a
-- deployment decision and wrong for this one: an operator watching spend, or reacting to a
-- provider incident, needs to stop paid calls NOW, without a rebuild, a restart or a deploy, and
-- needs the change to survive the next restart. An env var does none of that, and a restart to
-- apply one is the opposite of what somebody reaching for this switch wants.
--
-- It also has to be answerable afterwards: who paused it, and when. A toggle nobody can account
-- for is a toggle that gets left off.
--
-- Defaults TRUE, so nothing about an existing install changes when this migration runs. The switch
-- exists to be turned OFF deliberately.
--
-- Follows the s4_* columns above it exactly: the boolean, the moment, the actor, and a CHECK that
-- the moment is recorded. Same table, same single row, same idiom, so there is one place to look
-- for "what is switched on in this environment".

ALTER TABLE platform_settings
    ADD COLUMN ai_processing_enabled    BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN ai_processing_changed_at TIMESTAMPTZ,
    ADD COLUMN ai_processing_changed_by UUID REFERENCES users(id) ON DELETE SET NULL;

-- A CHANGE IS RECORDED, in the direction that matters.
--
-- Deliberately only constrains the OFF state. The default is on and was set by this migration
-- rather than by a person, so requiring a timestamp for it would mean inventing one; but nobody
-- should be able to pause the platform's paid work without the row saying when. Mirrors
-- s4_activation_is_recorded, which constrains its own non-default state for the same reason.
ALTER TABLE platform_settings
    ADD CONSTRAINT ai_processing_pause_is_recorded
        CHECK (ai_processing_enabled = TRUE OR ai_processing_changed_at IS NOT NULL);

COMMENT ON COLUMN platform_settings.ai_processing_enabled IS
    'Whether PAID AI calls in the manager verification and approval pipeline may be made: '
    'research, identity resolution and manager dedup. FALSE pauses new provider requests at the '
    'client boundary and before any budget is reserved. Observations are still collected, queued '
    'work is preserved, deterministic stages and valid cached evidence still run, and nothing '
    'about published profiles, career history, ratings or manual approval changes.';
COMMENT ON COLUMN platform_settings.ai_processing_changed_at IS
    'When ai_processing_enabled was last set by a person. Required whenever it is FALSE.';
COMMENT ON COLUMN platform_settings.ai_processing_changed_by IS
    'The admin who last set ai_processing_enabled. Nulled if that account is deleted, which loses '
    'the who and keeps the when.';
