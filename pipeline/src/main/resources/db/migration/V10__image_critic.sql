-- A separate review of each candidate image, made without the conversation:
-- {"defects":[{"text","severity"}], "previous":[{"text","status"}], "scores":{...}}.
-- critic_error is set instead when the review failed, so a missing review is never silent.
ALTER TABLE images ADD COLUMN critic JSONB;
ALTER TABLE images ADD COLUMN critic_error TEXT;
