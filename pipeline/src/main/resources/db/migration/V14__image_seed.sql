-- The seed ComfyUI actually used for an image, so any image can be reproduced.
-- NULL when it is not known (images made before this, or a resumed job).
ALTER TABLE images ADD COLUMN seed BIGINT;
