"""CLIP semantic similarity scorer — FastAPI HTTP sidecar.

Exposes POST /score → { image_uuid, clip_score, image_embedding, prompt_embedding }.
Model is loaded once at startup and held resident.  Stateless: no broker connection.
"""

import io
import math
import sys
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

import open_clip
import torch
from fastapi import FastAPI, HTTPException
from PIL import Image
from pydantic import BaseModel

sys.path.insert(0, str(Path(__file__).parent.parent.parent))
from config import load as _load_config  # noqa: E402
from config import resolve_backend

_cfg = _load_config()

model, _, preprocess = open_clip.create_model_and_transforms(
    _cfg.models["clip"]["name"],
    pretrained=_cfg.models["clip"]["pretrained"],
)
tokenizer = open_clip.get_tokenizer(_cfg.models["clip"]["name"])

_backend = resolve_backend(_cfg.compute["clip_scorer"]["backend"])
if _backend == "mps":
    _device = torch.device("mps")
elif _backend in ("cuda", "rocm"):
    _device = torch.device("cuda")
else:
    _device = torch.device("cpu")

model = model.to(_device)

app = FastAPI()


class ScoreRequest(BaseModel):
    image_uuid: str
    image_path: str
    prompt: str


class EmbedTextRequest(BaseModel):
    text: str


class CompareRequest(BaseModel):
    image_path: str
    texts: list[str]


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}


@app.post("/embed_text")
def embed_text(req: EmbedTextRequest) -> dict[str, Any]:
    text = tokenizer([req.text]).to(_device)
    with torch.no_grad():
        text_features = model.encode_text(text)
        text_features = text_features / text_features.norm(dim=-1, keepdim=True)
        embedding = text_features.squeeze().tolist()
    return {"embedding": embedding}


def _open_image(path: str) -> Image.Image:
    if path.startswith(("http://", "https://")):
        with urllib.request.urlopen(path) as resp:
            return Image.open(io.BytesIO(resp.read())).convert("RGB")
    return Image.open(path).convert("RGB")


@app.post("/score")
def score(req: ScoreRequest) -> dict[str, Any]:
    try:
        image = preprocess(_open_image(req.image_path)).unsqueeze(0).to(_device)
    except OSError as exc:
        raise HTTPException(status_code=422, detail=str(exc))
    text = tokenizer([req.prompt]).to(_device)
    truncated = _filled_context(text)
    with torch.no_grad():
        image_features = model.encode_image(image)
        image_features = image_features / image_features.norm(dim=-1, keepdim=True)
        text_features = model.encode_text(text)
        text_features = text_features / text_features.norm(dim=-1, keepdim=True)
        similarity = (image_features @ text_features.T).item()
        image_embedding = image_features.squeeze().tolist()
        prompt_embedding = text_features.squeeze().tolist()
    if not math.isfinite(similarity):
        # A silent 0.0 would read as a real, very low score; fail so the caller records the failure.
        raise HTTPException(status_code=500, detail=f"CLIP produced a non-finite similarity ({similarity})")
    return {
        "image_uuid": req.image_uuid,
        "clip_score": max(-1.0, min(1.0, similarity)),
        "image_embedding": image_embedding,
        "prompt_embedding": prompt_embedding,
        # The model reads at most 77 tokens: True means the end of the prompt was not scored.
        "prompt_truncated": truncated,
    }


# Several short phrases against one image: the image is encoded once, the texts in one batch.
# Each phrase is encoded under several templates and averaged, which steadies CLIP's text side.
_TEMPLATES = ("a photo of {}", "an image showing {}", "{} in the background", "a picture with {}")
_phrase_cache: dict[str, torch.Tensor] = {}
_PHRASE_CACHE_MAX = 1024


def _filled_context(tokens: torch.Tensor) -> bool:
    """True if the tokenised text fills the whole context window, so it fitted exactly or was cut off."""
    return bool(tokens[0, -1].item() != 0) if tokens.dim() == 2 else False


def _phrase_embedding(phrase: str) -> tuple[torch.Tensor, bool]:
    if phrase in _phrase_cache:
        return _phrase_cache[phrase], False
    tokens = tokenizer([t.format(phrase) for t in _TEMPLATES]).to(_device)
    cut = any(bool(row[-1].item() != 0) for row in tokens)
    with torch.no_grad():
        f = model.encode_text(tokens)
        f = f / f.norm(dim=-1, keepdim=True)
        m = f.mean(dim=0)
        m = m / m.norm()
    if len(_phrase_cache) >= _PHRASE_CACHE_MAX:
        _phrase_cache.clear()
    _phrase_cache[phrase] = m
    return m, cut


@app.post("/compare")
def compare(req: CompareRequest) -> dict[str, Any]:
    if not req.texts:
        raise HTTPException(status_code=422, detail="texts must not be empty")
    try:
        image = preprocess(_open_image(req.image_path)).unsqueeze(0).to(_device)
    except OSError as exc:
        raise HTTPException(status_code=422, detail=str(exc))
    embeddings, truncated = [], []
    for phrase in req.texts:
        emb, cut = _phrase_embedding(phrase)
        embeddings.append(emb)
        truncated.append(cut)
    with torch.no_grad():
        image_features = model.encode_image(image)
        image_features = image_features / image_features.norm(dim=-1, keepdim=True)
        sims = (torch.stack(embeddings) @ image_features.squeeze(0)).tolist()
    if not all(math.isfinite(v) for v in sims):
        raise HTTPException(status_code=500, detail="CLIP produced a non-finite similarity")
    return {"similarities": sims, "truncated": truncated}
