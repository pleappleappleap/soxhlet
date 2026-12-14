#!/bin/sh
# Tactical LLM component manager.
#
# macOS:          mlx_lm.server (MLX native, loads MLX model directory)
# Linux:          llama-server from llama.cpp (GGUF; MoE experts in system RAM)
#                 by default, or vLLM (NVFP4, NVIDIA Blackwell), chosen by
#                 linux.server in config.yaml
#
# Both backends expose an OpenAI-compatible API.
# Health check: GET /v1/models (neither server has a /health endpoint).
#
# Usage: tactical_llm.sh {start|stop|restart|status|health}

LOOP_DIR="$(cd "$(dirname "$0")" && pwd)"
SOXHLET_ROOT="${SOXHLET_ROOT:-$(dirname "$LOOP_DIR")}"
export SOXHLET_ROOT
. "$LOOP_DIR/lib/component.sh"

curl=/usr/bin/curl

_resolve() {
    LLM_SERVER_URL=$(yq '.tactical.model.server_url // "http://localhost:12001/v1"' "$CFG" 2>/dev/null)
    : "${LLM_SERVER_URL:=http://localhost:12001/v1}"
    LLM_PORT=$(echo "$LLM_SERVER_URL" | sed 's|.*://[^:/]*:||; s|/.*||')
    : "${LLM_PORT:=12001}"

    LLM_DIR=$(yq '.tactical.model.dir' "$CFG" 2>/dev/null)
    [ "$LLM_DIR" = "auto" ] || [ -z "$LLM_DIR" ] && LLM_DIR="$SCORERS/models/tactical"

    LLM_CTX=$(yq '.tactical.model.context_length // 8192' "$CFG" 2>/dev/null)
    : "${LLM_CTX:=8192}"

    if [ "$(uname -s)" = "Darwin" ]; then
        LLM_NAME=$(yq '.tactical.model.name' "$CFG" 2>/dev/null)
        : "${LLM_NAME:=}"
        LLM_BACKEND=mlx
    else
        LLM_NAME=$(yq '.tactical.model.linux.name' "$CFG" 2>/dev/null)
        : "${LLM_NAME:=}"
        LLM_BACKEND=$(yq '.tactical.model.linux.server // "llama_cpp"' "$CFG" 2>/dev/null)
        : "${LLM_BACKEND:=llama_cpp}"
    fi

    LLM_MODEL="$LLM_DIR/$LLM_NAME"
    LLM_LISTEN=$(component_listen tactical_llm)
}

# mlx_vlm.server loads its model on the first request and lists no model before then. The pipeline
# learns the model name from /v1/models when it starts, so a model that is not loaded yet leaves it
# with a name the server cannot use. This sends a one-token request to load the model. It runs in the
# background; "healthy" for this component means a model is listed, which happens once it has loaded.
_warm() {
    _n=0
    until $curl -sf --max-time 5 "http://localhost:${LLM_PORT}/v1/models" >/dev/null 2>&1; do
        _n=$((_n + 1))
        if [ "$_n" -ge 120 ]; then
            echo "tactical_llm warm-up: the server did not answer within 120s" >&2
            return 1
        fi
        sleep 1
    done
    _body=$(printf '{"model":"%s","max_tokens":1,"messages":[{"role":"user","content":"ok"}]}' "$LLM_MODEL")
    if ! $curl -sf --max-time 900 -H 'Content-Type: application/json' -d "$_body" \
            "http://localhost:${LLM_PORT}/v1/chat/completions" >/dev/null; then
        echo "tactical_llm warm-up: the model could not be loaded from $LLM_MODEL" >&2
        return 1
    fi
    echo "tactical_llm warm-up: model loaded"
}

_start() {
    _resolve
    if [ "$LLM_BACKEND" = "mlx" ]; then
        if [ ! -d "$LLM_MODEL" ]; then
            echo "==> tactical_llm: MLX model not found at $LLM_MODEL — run 'make models'" >&2
            return 1
        fi
        component_start tactical_llm \
            "$SVENV/bin/python" -m mlx_vlm.server \
            --model "$LLM_MODEL" \
            --port "$LLM_PORT" \
            --host "$LLM_LISTEN"
        _warm >>"$PIDDIR/tactical_llm.log" 2>&1 &
    elif [ "$LLM_BACKEND" = "vllm" ]; then
        # NVFP4 checkpoint on Blackwell. Untested. Tool calling is enabled because
        # the pipeline's agent uses OpenAI-style tools; the FP8 KV cache halves
        # cache memory.
        if [ ! -d "$LLM_MODEL" ]; then
            echo "==> tactical_llm: model directory not found at $LLM_MODEL — run 'make models'" >&2
            return 1
        fi
        component_start tactical_llm \
            "$VLLM_VENV/bin/python" -m vllm.entrypoints.openai.api_server \
            --model "$LLM_MODEL" \
            --port "$LLM_PORT" \
            --host "$LLM_LISTEN" \
            --max-model-len "$LLM_CTX" \
            --kv-cache-dtype fp8 \
            --enable-auto-tool-choice \
            --tool-call-parser qwen3_coder
    else
        if [ ! -f "$LLM_MODEL" ]; then
            echo "==> tactical_llm: GGUF model not found at $LLM_MODEL — run 'make models'" >&2
            return 1
        fi
        LLAMA_SERVER=$(yq '.tactical.model.linux.server_bin // ""' "$CFG" 2>/dev/null)
        [ -n "$LLAMA_SERVER" ] || LLAMA_SERVER=$(command -v llama-server)
        if [ -z "$LLAMA_SERVER" ]; then
            echo "==> tactical_llm: llama-server not found. Build llama.cpp (see INSTALL.md) or set tactical.model.linux.server_bin" >&2
            return 1
        fi
        # All layers go to the GPU (-ngl 999), except the MoE expert weights, which
        # stay in system RAM. --jinja enables the chat template that tool calling needs.
        # Untested on CUDA.
        LLM_MOE=$(yq '.tactical.model.linux.n_cpu_moe // "all"' "$CFG" 2>/dev/null)
        : "${LLM_MOE:=all}"
        set -- -m "$LLM_MODEL" --host "$LLM_LISTEN" --port "$LLM_PORT" -c "$LLM_CTX" -ngl 999 --jinja
        if [ "$LLM_MOE" = "all" ]; then
            set -- "$@" --cpu-moe
        else
            set -- "$@" --n-cpu-moe "$LLM_MOE"
        fi
        component_start tactical_llm "$LLAMA_SERVER" "$@"
    fi
}

case "${1:-status}" in
    start)   _start ;;
    stop)    component_stop tactical_llm ;;
    restart) component_stop tactical_llm; sleep 1; _start ;;
    status)  component_status tactical_llm ;;
    health)
        _resolve
        if component_check_healthy "http://localhost:${LLM_PORT}/v1/models" '"id"'; then
            printf "%-22s %s\n" "tactical_llm" "healthy"
        else
            printf "%-22s %s\n" "tactical_llm" "not ready"
            exit 1
        fi ;;
    *)       echo "Usage: $0 {start|stop|restart|status|health}" >&2; exit 1 ;;
esac
