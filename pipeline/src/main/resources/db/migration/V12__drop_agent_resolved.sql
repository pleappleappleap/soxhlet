-- Defect state is never carried from one generation to the next, so the "resolved" ledger is gone.
ALTER TABLE images DROP COLUMN agent_resolved;
