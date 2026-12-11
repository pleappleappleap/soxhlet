# Strategic LLM

Serves the strategic model with an OpenAI-compatible API on port 12005, using
`mlx_lm.server` on macOS and llama.cpp's `llama-server` or vLLM on Linux. Managed by
`strategic_llm.sh` and orchestrated by `strategic.sh`, normally through
`soxhlet.sh start strategic`.

## Role

The strategic LLM is meant to be the model behind the operator-facing
conversation agent. The operator talks only to it. Its job is to interpret
what the operator wants, notice when the tactical LLM is drifting away from
that intent, and give the tactical LLM better direction toward the north star.
The tactical LLM runs the generation loop beneath it. The full design is in the
Strategic Mode section of `ARCHITECTURE.pdf`.

It is involved in two ways:

1. **Operator-initiated**: the operator talks to it. In the intended design this
   is the normal path.
2. **Escalation**: the tactical side emits an `escalate` decision when it cannot
   proceed, and the strategic LLM takes over.

## Status

Only part of this exists. The model server, the mode switch, and a static page
are in place. The pipeline does not call the strategic model, and the operator
chats with a single agent backed by the tactical LLM.

- The earlier batch-review implementation (`StrategicLlmCaller` and its
  controller) was removed. The static page at `/strategic/` still calls
  `/strategic/status` and `/strategic/run`, which no longer exist.
- Strategic and Loop modes are mutually exclusive because of memory. Serving
  the operator through the strategic LLM while it directs a running tactical
  LLM needs both reachable at once.
- On `escalate` the pipeline shuts down, but nothing writes the
  `pipeline_events` row that the `loop.sh` monitor looks for, so the hand-off
  to strategic mode does not happen automatically.

- The system prompt in this directory describes the role but not yet the
  response format or tools, which depend on how the agent is split.

## Files

| File | Role |
|------|------|
| `strategic.sh` | Strategic mode manager: starts the LLM server and the pipeline |
| `strategic_llm.sh` | Component manager: start/stop/health for the LLM server |
| `system_prompt.md` | System prompt for the strategic role |

The strategic page is a static file served by the Spring Boot pipeline at
`/strategic/`. There is no separate UI server process.

## Model

Set in `config.yaml` under `strategic.model`; `make models` downloads it. It is
a large mixture-of-experts model.

- **macOS:** bf16, about 240 GB on disk. `mlx_lm.server` loads the safetensors
  directly and MLX demand-pages inactive expert weights from SSD, so the working
  set is bounded by available unified memory. bf16 is deliberate: when last
  tested, MLX's cost of unpacking quantized weights made quantized models slow.
  That may have improved, and a 4-bit model would be smaller, but the effect on
  speed and memory can only be found by testing.
- **Linux:** the default is a Q4_K_M GGUF of about 70 to 75 GB served by
  `llama-server`, with the expert weights kept in system RAM (`n_cpu_moe: all`).
  The machine needs about 96 GB of RAM but only a modest GPU. This has not been
  run yet. Setting `strategic.model.linux.server` to `vllm` serves an NVFP4
  checkpoint of about 75 GB entirely from GPU memory (a 96 GB-class card).

Thinking is always on in strategic mode.

## Management

```bash
# Normal use
soxhlet.sh start strategic
soxhlet.sh stop
soxhlet.sh status

# Strategic mode only (LLM server + pipeline)
strategic-llm/strategic.sh start
strategic-llm/strategic.sh health

# LLM server only
strategic-llm/strategic_llm.sh start
strategic-llm/strategic_llm.sh health    # GET /v1/models
```

## Health Check

Neither server has a `/health` endpoint. Use:

```bash
curl http://localhost:12005/v1/models
```
