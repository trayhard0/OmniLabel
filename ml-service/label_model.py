"""Per-label logistic regression trained on user examples, confirmations, and negatives.

Measured on BOTH frozen benchmarks (frozen_emails.json 250/7 and frozen_emails2.json 1000/15)
at k=10 maximin positives per label across familiar and sender-disjoint splits via
benchmark/eval_label_model.py:
  - Previous default (C=10.0, class_weight=None, thr=0.50): avg micro F0.5 = 0.5709
  - Selected global config (C=5.0, class_weight='balanced', thr=0.45): avg micro F0.5 = 0.8570
    * frozen250  familiar: P 0.96, R 0.86, FP 3,  FN 13
    * frozen250  sdisj:    P 0.93, R 0.74, FP 5,  FN 23
    * frozen1000 familiar: P 0.95, R 0.73, FP 12, FN 78
    * frozen1000 sdisj:    P 0.86, R 0.41, FP 19, FN 174
"""

import math
from typing import Any, Dict, List, Optional

import numpy as np
from sklearn.linear_model import LogisticRegression

from config import (
    LABEL_MODEL_C,
    LABEL_MODEL_CLASS_WEIGHT,
    LABEL_MODEL_FIELD_WEIGHTS,
    LABEL_MODEL_MAX_ITER,
    LABEL_MODEL_SEED,
    LABEL_MODEL_THRESHOLD,
)
from embedder import get_embedder

FIELD_WEIGHTS = LABEL_MODEL_FIELD_WEIGHTS


def _texts(
    emails: List[Dict[str, Any]],
    field: str,
    fallback_field: Optional[str] = None,
    empty_placeholder: str = "Empty",
) -> List[str]:
    out: List[str] = []
    for e in emails:
        text = (e.get(field) or "").strip()
        if not text and fallback_field:
            text = (e.get(fallback_field) or "").strip()
        out.append(text if text else empty_placeholder)
    return out


def embed_fields(emails: List[Dict[str, Any]]) -> np.ndarray:
    """Embed sender, subject, snippet separately; L2-normalize and scale by sqrt(weight)
    so dot products match the weighted field similarity used in benchmarks."""
    if not emails:
        return np.empty((0, 0), dtype=np.float32)
    embedder = get_embedder()
    parts = []
    for field, fallback, w, placeholder in (
        ("sender", "subject", FIELD_WEIGHTS[0], "Unknown sender"),
        ("subject", None, FIELD_WEIGHTS[1], "Empty subject"),
        ("snippet", "subject", FIELD_WEIGHTS[2], "Empty snippet"),
    ):
        vecs = embedder.encode(_texts(emails, field, fallback, placeholder))
        vecs = vecs / np.maximum(np.linalg.norm(vecs, axis=1, keepdims=True), 1e-9)
        parts.append(vecs * math.sqrt(w))
    return np.hstack(parts)


class LabelModel:
    """Independent binary classifier for one label.

    Uses balanced LogisticRegression so predicted scores remain comparable across
    labels with different positive-to-negative sample ratios under one global threshold.
    """

    def __init__(self, version: int = 1):
        self._model: Optional[LogisticRegression] = None
        self.version: int = version
        self.positive_count: int = 0
        self.negative_count: int = 0

    def train(
        self,
        positives: List[Dict[str, Any]],
        negatives: List[Dict[str, Any]],
        version: Optional[int] = None,
    ) -> "LabelModel":
        if not positives or not negatives:
            raise ValueError("need at least one positive and one negative example")
        x = embed_fields(list(positives) + list(negatives))
        y = np.array([1] * len(positives) + [0] * len(negatives), dtype=int)
        cw = None if LABEL_MODEL_CLASS_WEIGHT.lower() == "none" else LABEL_MODEL_CLASS_WEIGHT
        self._model = LogisticRegression(
            C=LABEL_MODEL_C,
            class_weight=cw,
            max_iter=LABEL_MODEL_MAX_ITER,
            random_state=LABEL_MODEL_SEED,
        ).fit(x, y)
        self.positive_count = len(positives)
        self.negative_count = len(negatives)
        if version is not None:
            self.version = version
        return self

    def predict_with_vectors(
        self,
        emails: List[Dict[str, Any]],
        vectors: np.ndarray,
        threshold: float = LABEL_MODEL_THRESHOLD,
    ) -> List[Dict[str, Any]]:
        """Score emails using precomputed field embeddings (embed-once multi-label path)."""
        if self._model is None:
            raise ValueError("model not trained")
        if not emails:
            return []
        probs = self._model.predict_proba(vectors)[:, 1]
        return [
            {
                "id": e.get("id", f"item-{i}"),
                "is_match": bool(p >= threshold),
                "score": round(float(p), 4),
            }
            for i, (e, p) in enumerate(zip(emails, probs))
        ]

    def predict(
        self,
        emails: List[Dict[str, Any]],
        threshold: float = LABEL_MODEL_THRESHOLD,
    ) -> List[Dict[str, Any]]:
        if not emails:
            return []
        vectors = embed_fields(emails)
        return self.predict_with_vectors(emails, vectors, threshold)
