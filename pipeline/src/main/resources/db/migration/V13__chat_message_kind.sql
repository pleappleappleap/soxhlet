-- What a stored chat message is, so the agent's context can leave out what must not carry over.
--   NULL      an ordinary message between the user and the agent
--   'note'    a progress note the agent posted for the user (what it is doing and why)
--   'scoring' the scoring result of one image
-- Each image is judged on its own: notes are not read back into the agent's context and old scoring
-- results are reduced to a line saying which image it was and what was tried.
ALTER TABLE chat_messages ADD COLUMN kind TEXT;
UPDATE chat_messages SET kind = 'scoring' WHERE role = 'user' AND content LIKE '[SCORING RESULT]%';
UPDATE chat_messages SET kind = 'note' WHERE role = 'assistant' AND (
       content LIKE 'Submitting the generation%' OR content LIKE 'What is wrong with the last image:%'
    OR content LIKE 'Looking at the image%' OR content LIKE 'Recording my assessment%'
    OR content LIKE 'Rendering and scoring%');
