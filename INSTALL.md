# Installation Guide

For architecture and design documentation see `ARCHITECTURE.pdf` (`make docs`).

---

## 1. Hardware Requirements

| Platform | Requirement | Minimum | Recommended |
|----------|-------------|---------|-------------|
| Apple Silicon (MPS) | Unified memory | 64 GB | 96 GB |
| NVIDIA (CUDA), AMD (ROCm) | GPU VRAM | 24 GB | 48 GB+ |
| NVIDIA (CUDA), AMD (ROCm) | System RAM | 48 GB | 96 GB+ |
| CPU only | System RAM | 64 GB | 128 GB+ |
| All platforms | Free disk | 100 GB | 200 GB |

CPU-only mode is supported but very slow.

The disk figures cover loop mode. The strategic LLM is a far larger download,
and its size depends on the platform: about 240 GB at bf16 on macOS (per the
notes in `config.yaml.default`), or about 70 to 75 GB for the 4-bit GGUF that is
the Linux default. Allow for that if you plan to run strategic mode.

The NVIDIA and AMD figures assume the Linux defaults, which keep each LLM's
mixture-of-experts weights in system RAM so the GPU needs little for them. They
are estimates from model sizes rather than measurements. In loop mode the GPU
needs roughly 21 to 31 GB (ComfyUI 7 to 14 GB, scorers 8 to 11 GB, and a few GB
for the tactical LLM), and about 20 GB of system RAM holds the tactical LLM's
experts. Strategic mode needs about 75 GB of system RAM for the strategic LLM's
experts and only a modest GPU. See the Memory Budget section of
`ARCHITECTURE.pdf`.

---

## 2. Bootstrap Prerequisites

These must be in place **before** you can run `make`. Everything else is
handled automatically by `make setup`.

### macOS

**Xcode Command Line Tools** (provides git, make, clang, curl):

```bash
xcode-select --install
```

**Homebrew** (the macOS package manager):

```bash
/bin/bash -c "$(curl -fsSL https://raw.githubusercontent.com/Homebrew/install/HEAD/install.sh)"
```

Follow the post-install instructions to add Homebrew to your PATH.

### Linux

Most distributions ship git and make. If not:

| Distro | Command |
|--------|---------|
| Debian / Ubuntu | `sudo apt install git make` |
| Fedora / RHEL | `sudo dnf install git make` |
| Arch | `sudo pacman -S git make` |
| openSUSE | `sudo zypper install git make` |

### Windows

1. **Git Bash**: install from https://git-scm.com/downloads. This provides
   bash, git, make, curl, and wget in one package. Run all `make` commands
   from the Git Bash terminal, not CMD or PowerShell.

2. **winget**: ships with Windows 11. On Windows 10, install the
   [App Installer](https://apps.microsoft.com/detail/9NBLGGH4NNS1) from the
   Microsoft Store. `make prereqs-system` uses winget to install Rancher
   Desktop, which provides K3s and `kubectl`.

### All platforms: clone the repository

```bash
git clone <repo-url> ~/soxhlet
cd ~/soxhlet
```

The pipeline scripts detect `SOXHLET_ROOT` automatically from their own
location. Adding it to your shell profile is optional but convenient when
running scripts from other directories:

```bash
export SOXHLET_ROOT=~/soxhlet
```

---

## 3. Setup

With the bootstrap in place, a single command handles everything:

```bash
make setup
```

This runs in order: system prerequisites, Python environments, default
configuration, model downloads, ComfyUI and custom nodes, K3s middleware
manifests, and the Java pipeline build. It is safe to re-run. The model
downloads are large; see the disk note in section 1.

### What `make setup` installs

| Step | What it does |
|------|-------------|
| `make prereqs-system` | Python 3.11, yq, Java 21, HuggingFace CLI, K3s / Colima |
| `make prereqs-python` | Root venv, scorers venv, ComfyUI venv, tactical-llm venv |
| `make config-default` | Creates `config.yaml` from defaults |
| `make models` | The tactical LLM and strategic LLM, plus the SD 1.5 checkpoint (and SDXL if `models.sdxl` has a source) and any LoRAs listed in `config.yaml`. It also still downloads an AI-artifact detector that the pipeline no longer uses. |
| `make comfyui-nodes` | ComfyUI custom nodes (inpaint and segment-anything) |
| `make middleware-apply` | Applies K3s manifests for Artemis, PostgreSQL, and SearXNG |
| `make build` | Ivy dependency resolution and `javac --release 21` |

### TeX (optional)

TeX is not installed by `make setup`. It is only needed to regenerate
`ARCHITECTURE.pdf` via `make docs`:

| Platform | Command |
|----------|---------|
| macOS | `brew install --cask mactex` |
| Linux | `sudo apt install texlive-full latexmk` (or equivalent) |
| Windows | Install MiKTeX from https://miktex.org/download |

### LLM serving on Linux

On macOS the LLMs are MLX models served by `mlx_lm.server`. On Linux they are
Q4_K_M GGUF files served by `llama-server` from llama.cpp, with the
mixture-of-experts weights kept in system RAM (`n_cpu_moe: all`) to keep GPU
memory low. This costs speed, not quality; lower `n_cpu_moe` to move some
experts onto the GPU. This default has not been run yet.

Build llama.cpp with GPU support, then either put `llama-server` on your `PATH`
or set `tactical.model.linux.server_bin` and `strategic.model.linux.server_bin`
in `config.yaml`:

```bash
git clone https://github.com/ggml-org/llama.cpp
cd llama.cpp
cmake -B build -DGGML_CUDA=ON        # -DGGML_HIP=ON for AMD ROCm
cmake --build build --config Release -j
# the binary is build/bin/llama-server
```

On NVIDIA Blackwell there is also a speed option: set `server: vllm` and use the
NVFP4 entries shown in the comments in `config.yaml.default`, after running
`make prereqs-vllm`. vLLM keeps all the weights in GPU memory, so the tactical
LLM needs about 21 GB of VRAM and the strategic LLM about 75 GB. vLLM is not
available on native Windows.

### Image generation checkpoint (ComfyUI)

`make models` fetches the SD 1.5 checkpoint named in `config.yaml`
(`models.sd15`). For SDXL, Flux, or any other ComfyUI-compatible model,
download the checkpoint yourself and place it in:

```
loop/ComfyUI/models/checkpoints/
```

The pipeline patches the configured checkpoint (`models.sd15.checkpoint`,
`models.sdxl.checkpoint`, or the Flux entries) into the workflow before
submitting it. If no checkpoint is configured, it uses the first one ComfyUI
reports as installed.

### Optional inpainting models

The SAM and Grounding DINO weights are not downloaded automatically (large
files, inpainting-only). Download them if you intend to use inpainting:

```bash
# Segment Anything (SAM), ~2.5 GB
mkdir -p loop/ComfyUI/models/sam
wget -q -O loop/ComfyUI/models/sam/sam_vit_h_4b8939.pth \
  "https://dl.fbaipublicfiles.com/segment_anything/sam_vit_h_4b8939.pth"

# Grounding DINO, ~660 MB
mkdir -p loop/ComfyUI/models/grounding-dino
wget -q -O loop/ComfyUI/models/grounding-dino/groundingdino_swint_ogc.pth \
  "https://github.com/IDEA-Research/GroundingDINO/releases/download/v0.1.0-alpha/groundingdino_swint_ogc.pth"
```

---

## 4. Configuration

`config.yaml` is the single source of truth for all components: shell
scripts, Python scorers, and the Java pipeline. You do not need to edit
`pipeline/src/main/resources/application.yml`; `loop.sh` reads `config.yaml`
and exports the corresponding Spring Boot environment variables before
starting the Java pipeline.

`make setup` creates `config.yaml` from `config.yaml.default`. Put changes
that should persist in the `.default` template. To customise values
interactively (requires `yq`):

```bash
make menuconfig
```

At minimum, verify these settings in `config.yaml`:

```yaml
compute:
  comfyui:
    backend: auto      # auto | mps | cuda | rocm | cpu
    port: 12006
    device_id:         # optional: integer index for eGPU or multi-GPU systems

broker:
  url: tcp://localhost:12008   # Artemis via port-forward from middleware.sh

database:
  postgres_url: jdbc:postgresql://localhost:12007/pipeline
  username: pipeline
  password: pipeline

thresholds:
  clip: 0.15           # reject images whose CLIP score is below this

tactical:
  model:
    server_url: http://localhost:12001/v1
  decisions:
    accept_clip_min: 0.20

strategic:
  model:
    server_url: http://localhost:12005/v1
```

The `backend: auto` setting detects the platform at startup: macOS uses MPS;
NVIDIA present, CUDA; AMD ROCm present, ROCm; otherwise CPU. Set
`device_id` to an integer device index when multiple GPUs are present.

The models behind the tactical LLM and strategic LLM are also chosen in
`config.yaml` (see the comments in `config.yaml.default`).

### Network exposure

Every component listens on `127.0.0.1` (this machine only) by default. Each
one has a `listen` setting under `compute`:

| Setting | Serves | Port |
|---|---|---|
| `compute.pipeline.listen` | the web UI (chat, gallery) and the API | 12000 |
| `compute.comfyui.listen` | ComfyUI, including ComfyUI-Manager | 12006 |
| `compute.tactical_llm.listen` | the tactical LLM's OpenAI-compatible API | 12001 |
| `compute.strategic_llm.listen` | the strategic LLM's API | 12005 |
| `compute.clip_scorer.listen` | the CLIP scorer | 12002 |

Set a value to `0.0.0.0` to accept connections on every interface, or to one
host address (a LAN or VPN address) to use that interface only. A change
takes effect at the next `./soxhlet.sh restart`.

**None of these services has authentication.** Anyone who can reach a port can
use it:

- The web UI lets them talk to the agent, start generations, and read the
  stored images and chat history.
- ComfyUI lets them run any workflow. Its Manager can install custom nodes,
  which run code on this machine, and download models.
- The LLM API lets them use the model with no limits, and the model is
  uncensored.

Open a port only on a network you control and trust, and keep it off an
untrusted LAN, shared Wi-Fi, or any network that is reachable from the
internet. The middleware (Postgres, Artemis, SearXNG) is forwarded to
`localhost` only and has no setting.

If the pipeline runs inside the k8s cluster, it reaches the host's LLM, CLIP
scorer and ComfyUI through `host.lima.internal`. Those three must then listen
on `0.0.0.0`.

---

## 5. First Run

```bash
./soxhlet.sh start
```

`soxhlet.sh start` starts middleware first, then the Loop components in
dependency order, blocking until each is healthy:

1. Middleware (Artemis on 12008, PostgreSQL on 12007, SearXNG on 12010)
2. ComfyUI (12006), the tactical LLM server (12001), and the CLIP (12002) scorer
3. Spring Boot pipeline (12000)

Open the browser UI at `http://localhost:12000`.

From the browser UI:
1. Create a **conversation** (a named project).
2. Describe what you want in the chat panel. The agent will usually ask about
   visual style first, then choose a model and start generating. Images appear
   in the gallery as they are generated and scored.

### Switching modes

`soxhlet.sh` runs one mode at a time. To switch to strategic mode:

```bash
./soxhlet.sh start strategic
```

This stops the Loop and starts the strategic LLM and the pipeline. Loop mode
always runs a background monitor: if the pipeline exits after an `escalate`
decision and a pending `mode_switch_requested` row exists in
`pipeline_events`, the monitor starts strategic mode automatically. The agent
does not currently write that row, so escalation does not hand off on its own
yet; start strategic mode manually. See `ARCHITECTURE.pdf` for the design.

---

## 6. Verification

### Browser UI

Open `http://localhost:12000`. Creating a conversation and sending a message
exercises the REST and chat WebSocket APIs end to end.

### Component health

```bash
./soxhlet.sh health
```

### Broker console

Open `http://localhost:12009` (credentials: **admin / admin**). Confirm the
following addresses appear under **Addresses** (all anycast):

- `loop.generate`
- `loop.generated`
- `loop.verdicts`
- `loop.retry`
- `loop.inpaint`
- `pipeline.dead`

### Dead-letter queue

Failed messages land in the `pipeline.dead` queue. Inspect them via the
Artemis console at `http://localhost:12009` under **Queues > pipeline.dead**.

### Tests

```bash
make test
```

---

## Stopping the Pipeline

```bash
./soxhlet.sh stop        # stop the active mode; middleware keeps running
./soxhlet.sh stop --all  # stop the active mode and middleware
```
