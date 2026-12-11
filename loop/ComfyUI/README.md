# ComfyUI

Image generation engine (SD 1.5, SDXL, and Flux workflows). Runs as a local HTTP server
on the port configured in `config.yaml` (default 12006). The pipeline submits
workflows and receives completion events through its REST API and WebSocket
interface, and reads the finished images from ComfyUI's output directory.

## Starting ComfyUI

ComfyUI is started automatically by `soxhlet.sh start`. To manage it
independently:

```bash
~/soxhlet/loop/comfyui.sh start
~/soxhlet/loop/comfyui.sh stop
~/soxhlet/loop/comfyui.sh health
```

## Model Directory Layout

```
models/
+-- checkpoints/        Generation checkpoints (SD 1.5, SDXL)
+-- loras/              LoRAs
+-- unet/, vae/, clip/  Flux model files
+-- controlnet/         ControlNet models
+-- sam/                Segment Anything Model (sam_vit_h_4b8939.pth)
\-- grounding-dino/     Grounding DINO (groundingdino_swint_ogc.pth)
```

## Workflow Development

1. Start ComfyUI via `soxhlet.sh start` and open `http://127.0.0.1:<port>`
2. Enable Dev Mode in Settings
3. Build workflow in browser UI
4. Click Save (API Format) to export to `loop/workflows/`

```
loop/workflows/
+-- sd15_base.json
\-- sdxl_base.json
```

The conversation agent chooses among these workflows at run time and can patch
them with graph operations.

## Custom Nodes

Installed by `make comfyui-nodes` (part of `make all` and `make setup`):

- comfyui-inpaint-nodes (github.com/Acly/comfyui-inpaint-nodes)
- comfyui_segment_anything (github.com/storyicon/comfyui_segment_anything)
