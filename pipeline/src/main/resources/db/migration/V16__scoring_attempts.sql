-- How many times scoring an image has failed. A failure used to be retried every two seconds for ever,
-- which held up every image behind it; after a bounded number of attempts it is recorded as a failure.
ALTER TABLE pending_scorings ADD COLUMN attempts INT NOT NULL DEFAULT 0;
