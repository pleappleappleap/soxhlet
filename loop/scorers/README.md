# Scorers

Two independent Python HTTP sidecars that evaluate each generated image. The
Spring Boot pipeline calls them directly via HTTP, one after the other, with no
broker connection.

## Components

| Component | Language | Role |
|-----------|----------|------|
| `clip_scorer.py` | Python (FastAPI) | CLIP semantic similarity and image embeddings; `/score` + `/embed_text` |
| `vlm_scorer.py` | Python (FastAPI) | Vision-language holistic evaluation; `/score` + `/analyze` |

`artifact_scorer.py` and its test file remain in this directory, but the
pipeline no longer calls the artifact scorer and `loop.sh` does not start it.

## Activating the Python Environment

```bash
source ~/soxhlet/loop/scorers/activate.sh
```

## Running Tests

```bash
cd ~/soxhlet/loop/scorers
venv/bin/pytest tests/ -v
```

The `tests/` directory covers:
- `test_clip_scorer.py`: CLIP scorer unit tests
- `test_vlm_scorer.py`: VLM scorer unit tests
- `test_artifact_scorer.py`: tests for the retired artifact scorer

### Full suite (lint + typecheck + Python tests)

```bash
cd ~/soxhlet/loop
make all
```

## Adding a New Scorer

1. Create `<name>_scorer.py` following the pattern in `clip_scorer.py`
2. Expose a `POST /score` endpoint that accepts `{ image_path: string }` and returns
   scorer-specific JSON
3. Add a component script (`loop/<name>_scorer.sh`) and start it from `loop/loop.sh`
4. Point the pipeline at it with a `sidecars.<name>-scorer.url` entry (see `SidecarConfig.java`)
5. Call the new scorer from `Scorer.java` alongside the existing two
6. Add the score fields to the `images` PostgreSQL table (Flyway migration)
7. Add tests to `tests/test_<name>_scorer.py`

## Model Storage

The model choices are set in `config.yaml`; `make models` downloads them.

```
models/
+-- vlm/                  macOS: a safetensors snapshot, loaded by mlx-vlm
|                         Linux: a GGUF file plus its mmproj file
+-- tactical/             macOS: an MLX model directory, served by mlx_lm.server
|                         Linux: a GGUF file served by llama-server, or (with
|                                linux.server: vllm) an NVFP4 directory
+-- strategic/            macOS: bf16 safetensors, served by mlx_lm.server
|                         Linux: as for tactical/
\-- artifact-detector/    unused (see above)
```
