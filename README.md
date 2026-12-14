# Soxhlet

An autonomous image generation system with a browser UI. Open the UI, describe
what you want in the chat panel, and an LLM agent generates images, scores
them, and refines its prompts until it has a candidate worth showing you. Each
image is scored for prompt adherence (CLIP) and holistic quality (a vision
language model), and compared with the active north star. The agent reads those
scores, decides whether to accept the image or try again with a revised prompt,
and asks you for input when it needs it. Every generated image, including
rejects, is stored with its embeddings for long-term memory across sessions.

Work is organised into **conversations** (named projects) and **workflows**
(individual generation runs). Each conversation keeps its chat history, a short
LLM-maintained memory of what you have confirmed, and your thumbs up/down
feedback, all of which the agent uses on later turns.

The system has two mutually exclusive modes plus shared middleware:

| Component | Contents | Lifecycle |
|-----------|----------|-----------|
| **Middleware** | Artemis, PostgreSQL, SearXNG (all in K3s) | Always on; persists across mode switches |
| **Loop** | ComfyUI, CLIP scorer, tactical LLM, pipeline | `soxhlet.sh start` |
| **Strategic** | Strategic LLM, pipeline | `soxhlet.sh start strategic` |

Loop and Strategic share the Spring Boot pipeline but cannot run
simultaneously, because the strategic model needs most of the machine's memory.

The intended end state is that you talk only to a conversation agent backed by
the strategic LLM, which in turn directs the tactical LLM that runs the loop.
That is not implemented yet. Today you chat with a single agent backed by the
tactical LLM. See the Strategic Mode section of `ARCHITECTURE.pdf`.

Messages between pipeline stages flow through ActiveMQ Artemis (AMQP 1.0).
Operational state lives in PostgreSQL (Flyway-managed; pgvector extension for
north-star similarity queries).

---

## Architecture Documentation

The authoritative design document is `ARCHITECTURE.pdf`. It covers the
component diagram, the conversation agent and its tools, address and queue
topology, the PostgreSQL schema, Narayana JTA transaction boundaries, the
strategic-mode design, memory budget, threshold calibration, and scale-out.

Generate it from source:

```bash
make docs         # requires a TeX distribution (MacTeX, TeX Live, MiKTeX)
open ARCHITECTURE.pdf
```

The LaTeX source is `ARCHITECTURE.tex` and is version-controlled alongside
the code. `make check-docs` verifies some of its claims, and those in
`MESSAGES.md`, against the source.

---

## Installation

Full step-by-step instructions are in **`INSTALL.md`**. The summary:

1. **Hardware**: 64 GB+ GPU memory (Apple unified memory, CUDA VRAM, or system RAM for CPU), ~100 GB free disk.
2. **System software**: Python 3.11, Java 21+, yq, K3s (Colima on macOS), `kubectl`,
   and the `hf` CLI. `make prereqs-system` installs these.
3. **Python venvs**: root (config utilities), scorers (PyTorch, mlx-vlm/llama-cpp,
   FastAPI, transformers), ComfyUI, and tactical-llm (ruff, pyright, pytest),
   `make prereqs-python` creates them. An optional vLLM venv (`make prereqs-vllm`) is for
   NVFP4 serving on NVIDIA Blackwell.
4. **Models**: `make models` downloads the tactical and strategic LLMs, and
   the SD 1.5 checkpoint, using the choices in `config.yaml`. Other generation
   checkpoints (SDXL, Flux) are placed in ComfyUI manually.
5. **Middleware**: `make middleware-apply` applies the K3s manifests. `soxhlet.sh`
   starts the workloads and sets up the port-forwards.
6. **Configuration**: `make config-default` (copies defaults); `make menuconfig` to customise.
7. **Build**: `make build`.

`make setup` runs all of the above in order.

---

## Quick Start

Once installed (see `INSTALL.md`):

```bash
# Start middleware and the Loop
~/soxhlet/soxhlet.sh start

# Open the browser UI
open http://localhost:12000

# Check on things
~/soxhlet/soxhlet.sh status
```

Create a conversation and describe what you want in the chat panel. The
gallery updates in real time as images are generated and scored.

`soxhlet.sh` is the single entry point for operating the system:

| Command | Effect |
|---------|--------|
| `start [loop\|strategic]` | Start middleware, then the requested mode (default `loop`). Stops the other mode first. |
| `stop [--all]` | Stop the active mode; with `--all`, middleware too |
| `restart [--all]` | Restart the active mode; with `--all`, middleware too |
| `status` | Table of middleware and mode components |
| `health` | Same table; exits 0 only if everything is healthy |
| `repair artemis` | Clear Artemis's lock directory and restart its pod (for `Init:Error` after an unclean shutdown) |

---

## Components

| Component | Language | Role |
|-----------|----------|------|
| `pipeline` | Java / Spring Boot | REST + WebSocket UI backend; drives ComfyUI; calls the scorer sidecars; hosts the per-conversation LLM agents |
| `clip_scorer.py` | Python / FastAPI | CLIP semantic similarity and image embeddings; `/score` + `/embed_text` |
| tactical LLM server | mlx_vlm (macOS), llama.cpp or vLLM (Linux) | Backs the conversation agent, which looks at each image itself; port 12001 |
| strategic LLM server | mlx_lm (macOS), llama.cpp or vLLM (Linux) | Strategic mode; port 12005 |

The models behind the two LLMs are chosen in `config.yaml`.

---

## Repository Layout

```
~/soxhlet/
+-- soxhlet.sh              Top-level manager: the one entry point for operation
+-- middleware.sh           Middleware manager (Artemis, PostgreSQL, SearXNG via K3s + port-forwards)
+-- INSTALL.md              Full installation guide
+-- ARCHITECTURE.tex        LaTeX source -> ARCHITECTURE.pdf (make docs)
+-- MESSAGES.md             Message and API contracts
+-- check_docs.py           Checks docs against source (make check-docs)
+-- config.yaml.default     Configuration template (config.yaml is the runtime copy)
+-- config.py               Python config loader
+-- menuconfig.py           Interactive TUI configuration editor
+-- model_picker.py         HuggingFace model browser
+-- scripts/                Model download script
+-- pipeline/               Java Spring Boot pipeline (REST, WebSocket, JMS workers, agents)
+-- middleware/k8s/         K8s manifests for Artemis, PostgreSQL, and SearXNG
+-- loop/
|   +-- loop.sh             Loop mode manager
|   +-- comfyui.sh          ComfyUI component manager
|   +-- tactical_llm.sh     Tactical LLM server component manager
|   +-- clip_scorer.sh      CLIP scorer component manager
|   +-- pipeline.sh         Java pipeline component manager
|   +-- lib/component.sh    Shared start/stop/health helpers
|   +-- tactical-llm/       System prompt for the conversation agent
|   +-- scorers/            Python HTTP scorer sidecars
|   \-- workflows/          ComfyUI workflow JSON files
\-- strategic-llm/          Strategic mode
    +-- strategic.sh        Strategic mode manager
    +-- strategic_llm.sh    Strategic LLM server component manager
    \-- system_prompt.md    System prompt for the strategic role
```

The loop and strategic scripts are normally run through `soxhlet.sh`, not
directly.

---

## Monitoring

- **Browser UI**: `http://localhost:12000`: real-time image gallery and chat
- **Strategic page**: `http://localhost:12000/strategic/`: static page for strategic mode
- **Artemis console**: `http://localhost:12009` (admin / admin by default)
- **Dead-letter queue**: Artemis console, Queues, `pipeline.dead`
- **Logs**: `/tmp/ai-loop/<component>.log`
- **Message contracts**: `MESSAGES.md` documents every address, publisher, consumer, payload, and endpoint

**Network exposure**: every component listens on `127.0.0.1` by default. Each has a
`compute.<name>.listen` setting in `config.yaml`. None of them has authentication, so open one
(`0.0.0.0`) only on a network you trust. See *Network exposure* in `INSTALL.md`.

## Tests

```bash
make test     # pytest (scorers + tactical-llm) + JUnit (pipeline)
make all      # venvs + ComfyUI + lint + typecheck + test + build
```
