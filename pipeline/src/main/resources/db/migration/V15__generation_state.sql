-- The state of the workflow a conversation generates with (workflow, model, settings, LoRAs, graph edits
-- including the checkpoint). It carries over from one submission to the next, so a submission only says
-- what it changes. See GenerationState.
CREATE TABLE generation_state (
    conversation_id UUID        PRIMARY KEY REFERENCES conversations ON DELETE CASCADE,
    state           JSONB       NOT NULL,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
