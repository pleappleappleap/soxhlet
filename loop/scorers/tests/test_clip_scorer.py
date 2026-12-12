from unittest.mock import patch

import torch


def _unit_feat() -> torch.Tensor:
    """512-d unit vector — dot product with itself == 1.0."""
    t = torch.ones(1, 512)
    return t / t.norm(dim=-1, keepdim=True)


def test_health(clip_client):
    resp = clip_client.get("/health")
    assert resp.status_code == 200
    assert resp.json() == {"status": "ok"}


def test_score_returns_expected_fields(clip_client):
    feat = _unit_feat()
    with (
        patch("clip_scorer.Image"),
        patch("clip_scorer.preprocess") as mock_pre,
        patch("clip_scorer.model") as mock_model,
        patch("clip_scorer.tokenizer") as mock_tok,
    ):
        mock_pre.return_value.unsqueeze.return_value.to.return_value = feat
        mock_model.encode_image.return_value = feat
        mock_model.encode_text.return_value = feat
        mock_tok.return_value = torch.zeros(1, 77, dtype=torch.long)

        resp = clip_client.post("/score", json={
            "image_uuid": "uuid-1",
            "image_path": "/tmp/fake.png",
            "prompt": "a cat",
        })

    assert resp.status_code == 200
    data = resp.json()
    assert data["image_uuid"] == "uuid-1"
    assert isinstance(data["clip_score"], float)
    assert -1.0 <= data["clip_score"] <= 1.0
    assert isinstance(data["image_embedding"], list)
    assert len(data["image_embedding"]) == 512
    assert isinstance(data["prompt_embedding"], list)
    assert len(data["prompt_embedding"]) == 512


def test_score_unit_vectors_give_similarity_one(clip_client):
    feat = _unit_feat()
    with (
        patch("clip_scorer.Image"),
        patch("clip_scorer.preprocess") as mock_pre,
        patch("clip_scorer.model") as mock_model,
        patch("clip_scorer.tokenizer") as mock_tok,
    ):
        mock_pre.return_value.unsqueeze.return_value.to.return_value = feat
        mock_model.encode_image.return_value = feat.clone()
        mock_model.encode_text.return_value = feat.clone()
        mock_tok.return_value = torch.zeros(1, 77, dtype=torch.long)

        resp = clip_client.post("/score", json={
            "image_uuid": "uuid-2",
            "image_path": "/tmp/fake.png",
            "prompt": "a cat",
        })

    assert resp.status_code == 200
    import pytest
    assert resp.json()["clip_score"] == pytest.approx(1.0, abs=1e-5)


def test_score_unreadable_image_returns_422(clip_client):
    with (
        patch("clip_scorer.preprocess") as mock_pre,
        patch("clip_scorer.Image"),
    ):
        mock_pre.side_effect = OSError("no such file")

        resp = clip_client.post("/score", json={
            "image_uuid": "uuid-3",
            "image_path": "/nonexistent/img.png",
            "prompt": "a cat",
        })

    assert resp.status_code == 422


def test_embed_text_returns_embedding(clip_client):
    feat = _unit_feat()
    with (
        patch("clip_scorer.tokenizer") as mock_tok,
        patch("clip_scorer.model") as mock_model,
    ):
        mock_tok.return_value = torch.zeros(1, 77, dtype=torch.long)
        mock_model.encode_text.return_value = feat

        resp = clip_client.post("/embed_text", json={"text": "a tiger"})

    assert resp.status_code == 200
    data = resp.json()
    assert "embedding" in data
    assert isinstance(data["embedding"], list)
    assert len(data["embedding"]) == 512


def test_embed_text_embedding_is_normalized(clip_client):
    feat = _unit_feat()
    with (
        patch("clip_scorer.tokenizer") as mock_tok,
        patch("clip_scorer.model") as mock_model,
    ):
        mock_tok.return_value = torch.zeros(1, 77, dtype=torch.long)
        mock_model.encode_text.return_value = feat

        resp = clip_client.post("/embed_text", json={"text": "a tiger"})

    import pytest
    embedding = resp.json()["embedding"]
    norm = sum(x * x for x in embedding) ** 0.5
    assert norm == pytest.approx(1.0, abs=1e-4)


def test_score_fails_loudly_on_a_non_finite_similarity(clip_client):
    nan_feat = torch.full((1, 512), float("nan"))
    with (
        patch("clip_scorer.Image"),
        patch("clip_scorer.preprocess") as mock_pre,
        patch("clip_scorer.model") as mock_model,
        patch("clip_scorer.tokenizer") as mock_tok,
    ):
        mock_pre.return_value.unsqueeze.return_value.to.return_value = nan_feat
        mock_model.encode_image.return_value = nan_feat
        mock_model.encode_text.return_value = nan_feat
        mock_tok.return_value = torch.zeros(1, 77, dtype=torch.long)

        resp = clip_client.post("/score", json={"image_uuid": "u", "image_path": "/tmp/x.png", "prompt": "a cat"})

    assert resp.status_code == 500
    assert "non-finite" in resp.json()["detail"]


def test_score_flags_a_prompt_that_fills_the_context(clip_client):
    feat = _unit_feat()
    full = torch.ones(1, 77, dtype=torch.long)
    with (
        patch("clip_scorer.Image"),
        patch("clip_scorer.preprocess") as mock_pre,
        patch("clip_scorer.model") as mock_model,
        patch("clip_scorer.tokenizer") as mock_tok,
    ):
        mock_pre.return_value.unsqueeze.return_value.to.return_value = feat
        mock_model.encode_image.return_value = feat
        mock_model.encode_text.return_value = feat
        mock_tok.return_value = full

        resp = clip_client.post("/score", json={"image_uuid": "u", "image_path": "/tmp/x.png", "prompt": "long"})

    assert resp.status_code == 200
    assert resp.json()["prompt_truncated"] is True


def test_compare_returns_one_similarity_per_text(clip_client):
    import clip_scorer

    clip_scorer._phrase_cache.clear()
    feat = _unit_feat()
    with (
        patch("clip_scorer.Image"),
        patch("clip_scorer.preprocess") as mock_pre,
        patch("clip_scorer.model") as mock_model,
        patch("clip_scorer.tokenizer") as mock_tok,
    ):
        mock_pre.return_value.unsqueeze.return_value.to.return_value = feat
        mock_model.encode_image.return_value = feat
        mock_model.encode_text.return_value = feat.repeat(4, 1)   # four templates per phrase
        mock_tok.return_value = torch.zeros(4, 77, dtype=torch.long)

        resp = clip_client.post("/compare", json={"image_path": "/tmp/x.png", "texts": ["space", "a kitchen", "a pool"]})

    assert resp.status_code == 200
    data = resp.json()
    assert len(data["similarities"]) == 3
    assert all(abs(v - 1.0) < 1e-4 for v in data["similarities"])
    assert data["truncated"] == [False, False, False]


def test_compare_rejects_an_empty_list(clip_client):
    resp = clip_client.post("/compare", json={"image_path": "/tmp/x.png", "texts": []})
    assert resp.status_code == 422
