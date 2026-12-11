-- The negative prompt actually sent to ComfyUI: the workflow's own plus what the agent added.
ALTER TABLE images ADD COLUMN negative_prompt TEXT;
