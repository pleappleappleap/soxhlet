# Message Schema Contracts

All messages are JSON-encoded UTF-8. The pipeline uses ActiveMQ Artemis with
AMQP 1.0 (all queues are consumed by the Spring Boot pipeline).

Address types: **anycast** = queue semantics (one consumer receives).
All addresses below use anycast routing.

---

## Anycast Addresses

### `loop.generate`
**Publishers:** `ConversationAgent` (the `submit_generation` tool), `WorkflowController` (workflow start-run)
**Consumer:** `ComfyUiWorker`
**Protocol:** AMQP 1.0

```json
{
  "image_uuid":      "string",
  "session_uuid":    "string",
  "workflow_id":     "string",
  "conversation_id": "string",
  "sequence_number": "integer",
  "workflow_path":   "string",
  "prompt":          "string",
  "model_type":      "string (optional: 'auto' | 'sd15' | 'sdxl' | 'flux')",
  "workflow_params": {
    "KSampler":         {"steps": "integer", "cfg": "float",
                         "sampler_name": "string", "scheduler": "string",
                         "seed": "integer (optional; negative or absent = random)"},
    "EmptyLatentImage": {"width": "integer", "height": "integer"}
  },
  "graph_ops": "array (optional: workflow graph patch operations)",
  "loras":     "array (optional: LoRA entries to inject)"
}
```

A retry is not a separate message type. When the agent decides to retry, it
calls `submit_generation` again with a revised prompt, which publishes a new
`loop.generate` message.

### `loop.retry`
**Publisher:** none (unused)
**Consumer:** `ComfyUiWorker` (listener registered)
**Protocol:** AMQP 1.0

Same schema as `loop.generate`. Nothing currently publishes to this address.
It was used before retries moved into the conversation agent.

### `loop.inpaint`
**Publisher:** none (not yet implemented)
**Consumer:** `ComfyUiWorker` (listener registered; queue is currently dead)
**Protocol:** AMQP 1.0

Inpainting is not implemented. `loop.inpaint` has a registered JMS listener in
`ComfyUiWorker` but receives no messages.

### `loop.generated`
**Publisher:** `ComfyUiWorker` (after ComfyUI generation completes)
**Consumer:** `Scorer`
**Protocol:** AMQP 1.0

```json
{
  "image_uuid":      "string",
  "session_uuid":    "string",
  "workflow_id":     "string",
  "conversation_id": "string",
  "sequence_number": "integer",
  "prompt_id":       "string",
  "image_path":      "string (file:// URI into the ComfyUI output directory)",
  "prompt":          "string",
  "workflow_path":   "string",
  "workflow_params": "object"
}
```

### `loop.verdicts`
**Publisher:** `Scorer` (candidates only: images that pass the CLIP threshold)
**Consumer:** `ConversationAgentManager`
**Protocol:** AMQP 1.0

`ConversationAgentManager` stages each verdict in the `pending_decisions`
table as a crash-recovery record. It does not wake the conversation agent. The
agent collects scoring results itself by polling the `images` table through
its `wait_for_result` tool.

```json
{
  "image_uuid":      "string",
  "verdict":         "string (always 'candidate')",
  "session_uuid":    "string",
  "workflow_id":     "string",
  "conversation_id": "string",
  "sequence_number": "integer",
  "prompt":          "string",
  "workflow_path":   "string",
  "image_path":      "string",
  "scores": {
    "clip_score":           "float 0.0-1.0",
    "vlm_scores": {
      "photorealism":             "float 0-10",
      "anatomical_coherence":     "float 0-10",
      "interaction_plausibility": "float 0-10",
      "lighting_consistency":     "float 0-10",
      "prompt_adherence":         "float 0-10"
    },
    "north_star_similarity": "float 0.0-1.0 (omitted if no active north star)"
  },
  "vlm_issues":  ["string"],
  "vlm_recs":    ["string"]
}
```

Images rejected by the CLIP threshold are written to PostgreSQL with
`verdict = 'rejected'` and `rejection_reason = 'clip_threshold'` but are not
published to any queue. The agent still sees them, because `wait_for_result`
reads the `images` table.

### `pipeline.dead`
**Publisher:** Artemis DLX (from all failed queues)
**Consumer:** none (inspect via Artemis console at `http://localhost:12009`)
**Protocol:** AMQP 1.0

Original message body preserved. Artemis adds headers:
- `_AMQ_ORIG_ADDRESS`: source address
- `_AMQ_ORIG_ROUTING_TYPE`: anycast or multicast
- `_AMQ_ACTUAL_EXPIRY`: when the message expired (if applicable)

---

## Scorer HTTP API

The two scorer sidecars are stateless HTTP services. They are called directly
by the `Scorer` Java class (not via the broker), one after the other.

### CLIP scorer: `http://localhost:12002`

```
POST /score
{ "image_uuid": "string", "image_path": "string", "prompt": "string" }
-> { "image_uuid": "string", "clip_score": "float 0.0-1.0",
     "image_embedding": "array[float]", "prompt_embedding": "array[float]" }

POST /embed_text
{ "text": "string" }
-> { "embedding": "array[float]" }
```

`image_path` may be a local path, a `file://` URI, or an `http(s)` URL.
Embeddings have one value per CLIP dimension (768 for the default ViT-L-14).
The pipeline stores them as text in pgvector format, so the database does not
depend on the dimension.

### VLM scorer: `http://localhost:12004`

```
POST /score
{ "image_uuid": "string", "image_path": "string", "prompt": "string",
  "eval_prompt": "string (optional: replaces the default evaluation prompt)" }
-> { "image_uuid": "string", "photorealism": float, "anatomical_coherence": float,
     "interaction_plausibility": float, "lighting_consistency": float,
     "prompt_adherence": float, "issues": [...], "recommendations": [...] }

POST /analyze
{ "image_url": "string", "question": "string" }
-> { "answer": "string" }
```

`eval_prompt` is the most recent row in `session_vlm_prompts` for the
conversation, if the agent has recorded one. The `/analyze` endpoint is called
by `ConversationAgent` through its `analyze_image` tool.

---

## Pipeline REST and WebSocket API

The Spring Boot pipeline exposes the following endpoints on port 12000:

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/` | Serves the browser UI (`static/index.html`) |
| `GET` | `/strategic/` | Serves the static strategic-mode page (`static/strategic/index.html`) |
| `GET` | `/conversations` | List non-archived conversations with their workflows |
| `POST` | `/session/start` | Create a new conversation (writes to PostgreSQL) |
| `PATCH` | `/conversations/{id}` | Rename a conversation |
| `DELETE` | `/conversations/{id}` | Archive a conversation |
| `POST` | `/conversations/{id}/cancel` | Mark a conversation cancelled |
| `POST` | `/workflow/new` | Create a new workflow and start a run |
| `POST` | `/workflow/{id}/resume` | Resume an existing workflow with new budget |
| `POST` | `/workflow/{id}/start-run` | Publish a `loop.generate` message to start generation |
| `POST` | `/feedback` | Submit a thumbs rating |
| `GET` | `/history` | Fetch recent chat and feedback (`conversation_id`, optional `workflow_id`, `limit`) |
| `GET` | `/image/{uuid}` | Serve a generated image (local file) |
| `POST` | `/north-star` | Write a new north star directly |
| `WS` | `/ws/gallery` | Pushes `image_ready` and `decision` events to browsers |
| `WS` | `/ws/chat` | Chat with the conversation agent |

The static strategic page still calls `/strategic/status` and `/strategic/run`.
Those endpoints were removed with the earlier batch-review implementation and
do not currently exist.

### WebSocket chat

The browser sends JSON messages on `/ws/chat`:

```json
{ "type": "subscribe", "conversation_id": "string" }
{ "conversation_id": "string", "message": "string" }
```

The first form subscribes the socket to a conversation's events. The second
sends a user message, which is stored in `chat_messages` and handed to the
conversation's agent. The server pushes these events, each tagged with its
`conversation_id`:

| `type` | Other fields | Meaning |
|--------|--------------|---------|
| `chunk` | `text` | Reply text from the agent |
| `done` | | End of the agent's turn |
| `progress` | `text` | Status text during long tool calls |
| `error` | `text` | The turn failed |
| `conv_renamed` | `name` | The conversation was auto-titled |

### WebSocket gallery events

The `/ws/gallery` WebSocket pushes two event types to connected browsers:

**`image_ready`**: emitted by `ComfyUiWorker` after generation:
```json
{ "type": "image_ready", "image_uuid": "string", "workflow_id": "string",
  "conversation_id": "string", "sequence_number": "integer" }
```

**`decision`**: emitted by `ConversationAgent` when it accepts an image:
```json
{
  "type":            "decision",
  "image_uuid":      "string",
  "decision":        "accept",
  "reasoning":       "string",
  "confidence":      "float 0.0-1.0",
  "workflow_id":     "string",
  "conversation_id": "string"
}
```
