# Loop Subsystem

The generation loop. An LLM agent (one per conversation, hosted in the Java
pipeline) submits generation requests to the `loop.generate` queue. ComfyUI
generates the image, the scorer sidecars evaluate it, and the agent reads the
scores and decides whether to accept it or try again.

## Components

| Component | Language | Role |
|-----------|----------|------|
| `pipeline` | Java / Spring Boot | Browser UI backend; drives ComfyUI; calls the scorer sidecars; hosts the conversation agents |
| `clip_scorer.py` | Python (FastAPI) | CLIP semantic similarity and image embeddings; exposes `/score` and `/embed_text` |
| tactical LLM server | mlx_lm (macOS), llama.cpp or vLLM (Linux) | Backs the conversation agent; port 12001 |

## Starting the Loop

Use the top-level manager:

```bash
~/soxhlet/soxhlet.sh start
```

This starts middleware if needed, then calls `loop/loop.sh`, which starts the
components in dependency order:
1. Middleware: Artemis, PostgreSQL, and SearXNG (K3s via `middleware.sh`); port-forwards to 12007, 12008/12009, and 12010
2. ComfyUI (port 12006), the tactical LLM server (port 12001), and the CLIP (12002) scorer; `loop.sh` waits until all are healthy
3. Spring Boot pipeline (port 12000)

`loop.sh` also forks a background monitor that starts strategic mode if the
pipeline exits after an `escalate` decision with a pending row in
`pipeline_events`.

## Stopping the Loop

```bash
~/soxhlet/soxhlet.sh stop
```

## Scripts

| Script | Role |
|--------|------|
| `loop.sh` | Loop mode manager (start, stop, restart, status, health) |
| `comfyui.sh`, `tactical_llm.sh`, `clip_scorer.sh`, `pipeline.sh` | Per-component start/stop/health |
| `lib/component.sh` | Shared helpers: PID files, log files, health waits |

Component logs are in `/tmp/ai-loop/<component>.log`.

## Monitoring

- **Browser UI**: http://localhost:12000, with a real-time image gallery and chat
- **Artemis management console**: http://localhost:12009

## Address Topology

```
loop.generate    [anycast / AMQP 1.0]  ConversationAgent / WorkflowController -> ComfyUiWorker
loop.generated   [anycast / AMQP 1.0]  ComfyUiWorker -> Scorer
loop.verdicts    [anycast / AMQP 1.0]  Scorer (candidates only) -> ConversationAgentManager
loop.retry       [anycast / AMQP 1.0]  (no publisher) -> ComfyUiWorker
loop.inpaint     [anycast / AMQP 1.0]  (no publisher) -> ComfyUiWorker
pipeline.dead    [anycast / AMQP 1.0]  DLX -> (no active consumer)
```

Images below the CLIP threshold are written to PostgreSQL but not published to
any queue. The agent reads results by polling the `images` table;
`ConversationAgentManager` consumes `loop.verdicts` only to stage a recovery
record in `pending_decisions`. A retry is a new message on `loop.generate`.

WebSocket events (`image_ready`, `decision`, and the chat events) are
broadcast directly in-process by `GalleryBroadcastService` and
`ChatBroadcastService`. They do not go through the broker.

## Threshold Configuration

Thresholds are set in `config.yaml`:

```yaml
thresholds:
  clip:                0.15   # reject if CLIP score < this
  score_timeout_secs:  60

tactical:
  decisions:
    accept_clip_min:     0.20
```

`loop.sh` exports these as Spring Boot environment variables when it starts
the pipeline, so changes take effect after `soxhlet.sh restart`. The CLIP
threshold is enforced by the `Scorer`. The accept thresholds are written into
the agent's context and applied by the agent itself.

`tactical.prompt` chooses the agent's system prompt: `full` (the default,
`tactical-llm/system_prompt.md`) or `minimal` (`tactical-llm/system_prompt_minimal.md`:
look at each image, check it against the user's own words, retry without asking).
The guards in the code apply to both. Any other value stops `loop.sh` with an error.
`tactical.critic: false` turns the independent review off: it is neither run nor shown to the
agent, so the agent works from its own view of each image (default `true`).

See ARCHITECTURE.pdf for the calibration procedure.
