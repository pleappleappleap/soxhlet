#!/bin/sh
# Strategic LLM component manager.
#
# macOS:          mlx_lm.server (MLX native, loads MLX model directory)
# Linux:          llama-server from llama.cpp (GGUF; MoE experts in system RAM)
#                 by default, or vLLM (NVFP4, NVIDIA Blackwell), chosen by
#                 linux.server in config.yaml
#
# Both backends expose an OpenAI-compatible API.
# Health check: GET /v1/models (neither server has a /health endpoint).
#
# Usage: strategic_llm.sh {start|stop|restart|status|health}

STRATEGIC_DIR="$(cd "$(dirname "$0")" && pwd)"
SOXHLET_ROOT="${SOXHLET_ROOT:-$(dirname "$STRATEGIC_DIR")}"
export SOXHLET_ROOT
. "$SOXHLET_ROOT/loop/lib/component.sh"

_resolve() {
    LLM_SERVER_URL=$(yq '.strategic.model.server_url // "http://localhost:12005/v1"' "$CFG" 2>/dev/null)
    : "${LLM_SERVER_URL:=http://localhost:12005/v1}"
    LLM_PORT=$(echo "$LLM_SERVER_URL" | sed 's|.*://[^:/]*:||; s|/.*||')
    : "${LLM_PORT:=12005}"
    LLM_LISTEN=$(component_listen strategic_llm)

    LLM_DIR=$(yq '.strategic.model.dir' "$CFG" 2>/dev/null)
    [ "$LLM_DIR" = "auto" ] || [ -z "$LLM_DIR" ] && LLM_DIR="$SCORERS/models/strategic"

    LLM_CTX=$(yq '.strategic.model.context_length // 32768' "$CFG" 2>/dev/null)
    : "${LLM_CTX:=32768}"

    if [ "$(uname -s)" = "Darwin" ]; then
        LLM_NAME=$(yq '.strategic.model.name' "$CFG" 2>/dev/null)
        : "${LLM_NAME:=}"
        LLM_BACKEND=mlx
    else
        LLM_NAME=$(yq '.strategic.model.linux.name' "$CFG" 2>/dev/null)
        : "${LLM_NAME:=}"
        LLM_BACKEND=$(yq '.strategic.model.linux.server // "llama_cpp"' "$CFG" 2>/dev/null)
        : "${LLM_BACKEND:=llama_cpp}"
    fi

    LLM_MODEL="$LLM_DIR/$LLM_NAME"
}

_start() {
    _resolve
    if [ "$LLM_BACKEND" = "mlx" ]; then
        if [ ! -d "$LLM_MODEL" ]; then
            echo "==> strategic_llm: MLX model not found at $LLM_MODEL — run 'make models'" >&2
            return 1
        fi
        component_start strategic_llm \
            "$SVENV/bin/python" -m mlx_lm.server \
            --model "$LLM_MODEL" \
            --port "$LLM_PORT" \
            --host "$LLM_LISTEN"
    elif [ "$LLM_BACKEND" = "vllm" ]; then
        # NVFP4 checkpoint on Blackwell. Untested. Tool calling is enabled because
        # the pipeline's agent uses OpenAI-style tools; the FP8 KV cache halves
        # cache memory.
        if [ ! -d "$LLM_MODEL" ]; then
            echo "==> strategic_llm: model directory not found at $LLM_MODEL — run 'make models'" >&2
            return 1
        fi
        component_start strategic_llm \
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
            echo "==> strategic_llm: GGUF model not found at $LLM_MODEL — run 'make models'" >&2
            return 1
        fi
        LLAMA_SERVER=$(yq '.strategic.model.linux.server_bin // ""' "$CFG" 2>/dev/null)
        [ -n "$LLAMA_SERVER" ] || LLAMA_SERVER=$(command -v llama-server)
        if [ -z "$LLAMA_SERVER" ]; then
            echo "==> strategic_llm: llama-server not found. Build llama.cpp (see INSTALL.md) or set strategic.model.linux.server_bin" >&2
            return 1
        fi
        # All layers go to the GPU (-ngl 999), except the MoE expert weights, which
        # stay in system RAM. --jinja enables the chat template that tool calling needs.
        # Untested on CUDA.
        LLM_MOE=$(yq '.strategic.model.linux.n_cpu_moe // "all"' "$CFG" 2>/dev/null)
        : "${LLM_MOE:=all}"
        set -- -m "$LLM_MODEL" --host "$LLM_LISTEN" --port "$LLM_PORT" -c "$LLM_CTX" -ngl 999 --jinja
        if [ "$LLM_MOE" = "all" ]; then
            set -- "$@" --cpu-moe
        else
            set -- "$@" --n-cpu-moe "$LLM_MOE"
        fi
        component_start strategic_llm "$LLAMA_SERVER" "$@"
    fi
}

case "${1:-status}" in
    start)   _start ;;
    stop)    component_stop strategic_llm ;;
    restart) component_stop strategic_llm; sleep 1; _start ;;
    status)  component_status strategic_llm ;;
    health)
        _resolve
        if component_check_healthy "http://localhost:${LLM_PORT}/v1/models"; then
            printf "%-22s %s\n" "strategic_llm" "healthy"
        else
            printf "%-22s %s\n" "strategic_llm" "not ready"
            exit 1
        fi ;;
    *)       echo "Usage: $0 {start|stop|restart|status|health}" >&2; exit 1 ;;
esac
