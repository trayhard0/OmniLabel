"""Per-label logistic regression trained on user examples.

Measured Dec 27, 2026 on frozen_emails2.json (1000 emails, 15 labels):
10 positives/label already beats anchor similarity (familiar FP35 FN74
vs FP57 FN102); most gain lands by ~40 confirmations/label, then flattens.
Confirmations and unlabels accumulate into the training set.
"""
import math
import numpy as np
from sklearn.linear_model import LogisticRegression
from embedder import get_embedder

FIELD_WEIGHTS = (0.33, 0.33, 0.34)  # sender, subject, snippet


def _texts(emails, field, fallback_field=None):
    out = []
    for e in emails:
        text = (e.get(field) or "").strip()
        if not text and fallback_field:
            text = (e.get(fallback_field) or "").strip()
        out.append(text if text else "Empty subject")
    return out


def embed_fields(emails):
    """Embed sender, subject, snippet separately; scale by sqrt(weight)
    so dot products match the weighted similarity used in benchmarks."""
    embedder = get_embedder()
    parts = []
    for field, fallback, w in (
        ("sender", "subject", FIELD_WEIGHTS[0]),
        ("subject", None, FIELD_WEIGHTS[1]),
        ("snippet", "subject", FIELD_WEIGHTS[2]),
    ):
        vecs = embedder.encode(_texts(emails, field, fallback))
        vecs = vecs / np.maximum(np.linalg.norm(vecs, axis=1, keepdims=True), 1e-9)
        parts.append(vecs * math.sqrt(w))
    return np.hstack(parts)


class LabelModel:
    """One label. Train on positives (examples + confirmations) and
    negatives (unlabels + sampled non-matches). Retrain is milliseconds."""

    def __init__(self):
        self._model = None

    def train(self, positives, negatives):
        if not positives or not negatives:
            raise ValueError("need at least one positive and one negative")
        x = embed_fields(list(positives) + list(negatives))
        y = np.array([1] * len(positives) + [0] * len(negatives))
        self._model = LogisticRegression(C=10, max_iter=1000).fit(x, y)
        return self

    def predict(self, emails, threshold=0.5):
        if self._model is None:
            raise ValueError("model not trained")
        if not emails:
            return []
        probs = self._model.predict_proba(embed_fields(emails))[:, 1]
        return [
            {"id": e.get("id", f"item-{i}"), "is_match": bool(p >= threshold),
             "probability": round(float(p), 4)}
            for i, (e, p) in enumerate(zip(emails, probs))
        ]
