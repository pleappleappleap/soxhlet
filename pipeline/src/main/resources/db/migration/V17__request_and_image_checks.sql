-- What a conversation's request says an image must show, as short phrases worked out from the user's own words
-- (see IntentChecks). The latest row of a conversation is the current one.
CREATE TABLE request_checks (
    id              BIGSERIAL   PRIMARY KEY,
    conversation_id UUID        NOT NULL REFERENCES conversations ON DELETE CASCADE,
    checks          JSONB,
    error           TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX request_checks_conversation ON request_checks (conversation_id, id DESC);

-- A cheap CLIP check of one thing the request asked for, recorded for every image (see SettingCheck). Recording
-- only for now: nothing acts on it until the numbers have been compared with real judgements.
CREATE TABLE image_checks (
    image_uuid   UUID        NOT NULL,
    check_name   TEXT        NOT NULL,
    phrase       TEXT,
    target_sim   DOUBLE PRECISION,
    rival_sim    DOUBLE PRECISION,
    rival_phrase TEXT,
    margin       DOUBLE PRECISION,
    truncated    BOOLEAN,
    error        TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (image_uuid, check_name)
);
