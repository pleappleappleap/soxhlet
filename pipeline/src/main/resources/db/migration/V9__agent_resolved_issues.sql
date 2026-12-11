-- Problems from the previous attempt that the agent says its latest image fixed.
-- Together with agent_issues this is the issue ledger the retry guard reads.
ALTER TABLE images ADD COLUMN agent_resolved TEXT[];
