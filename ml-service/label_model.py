"""Per-label logistic regression trained on user examples, confirmations, and cleaner negatives.

Selected strictly on familiar splits across BOTH frozen benchmarks
(frozen_emails.json 250/7 and frozen_emails2.json 1000/15) at k=10 under
production-realistic sampling (10 seeds, sender-disjoint untouched).
See benchmark/ablation_study.py and benchmark/BENCHMARK_REPORT.md for exact tables.

Stack kept (each validated one-at-a-time on familiar splits):
  - Cleaner negatives: sample up to 200 unlabeled negatives, drop any sampled
    negative with cosine > 0.45 to a positive; add other labels' examples with
    cosine <= 0.75. Explicit user rejections are NEVER filtered.
  - Field weights: sender 0.25, subject 0.50, snippet 0.25.
  - Word features: stateless HashingVectorizer 1-2grams (2^15 bins), weight 0.5.
  - Model: balanced LogisticRegression (C=8.0), single global threshold 0.45.
"""

import math
from typing import Any, Dict, List, Optional, Tuple

import numpy as np
from scipy import sparse
from sklearn.feature_extraction.text import HashingVectorizer
from sklearn.linear_model import LogisticRegression

from config import (
    LABEL_MODEL_C,
    LABEL_MODEL_CLASS_WEIGHT,
    LABEL_MODEL_FIELD_WEIGHTS,
    LABEL_MODEL_MAX_ITER,
    LABEL_MODEL_NEG_POS_COSINE_CUTOFF,
    LABEL_MODEL_OTHER_LABEL_COSINE_CUTOFF,
    LABEL_MODEL_SEED,
    LABEL_MODEL_THRESHOLD,
    LABEL_MODEL_WORD_N_FEATURES,
    LABEL_MODEL_WORD_WEIGHT,
)
from embedder import get_embedder

FIELD_WEIGHTS = LABEL_MODEL_FIELD_WEIGHTS

_WORD_VECTORIZER = HashingVectorizer(
    ngram_range=(1, 2),
    n_features=LABEL_MODEL_WORD_N_FEATURES,
    alternate_sign=False,
    norm="l2",
    lowercase=True,
)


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


def embed_dense_fields(
    emails: List[Dict[str, Any]],
    field_weights: Tuple[float, float, float] = FIELD_WEIGHTS,
) -> np.ndarray:
    """Embed sender, subject, snippet in ONE batched encode call; L2-normalize each and scale by sqrt(weight)."""
    if not emails:
        return np.empty((0, 0), dtype=np.float32)
    embedder = get_embedder()
    n = len(emails)
    s_texts = _texts(emails, "sender", "subject", "Unknown sender")
    j_texts = _texts(emails, "subject", None, "Empty subject")
    b_texts = _texts(emails, "snippet", "subject", "Empty snippet")
    all_vecs = np.asarray(embedder.encode(s_texts + j_texts + b_texts), dtype=np.float32)
    parts = []
    for idx, w in enumerate(field_weights):
        vecs = all_vecs[idx * n : (idx + 1) * n]
        vecs = vecs / np.maximum(np.linalg.norm(vecs, axis=1, keepdims=True), 1e-9)
        parts.append(vecs * math.sqrt(w))
    return np.hstack(parts).astype(np.float32, copy=False)


def build_word_matrix(
    emails: List[Dict[str, Any]],
    word_weight: float = LABEL_MODEL_WORD_WEIGHT,
) -> sparse.csr_matrix:
    """Build stateless hashed word 1-2gram features scaled by sqrt(word_weight)."""
    if not emails:
        return sparse.csr_matrix((0, LABEL_MODEL_WORD_N_FEATURES), dtype=np.float32)
    texts = [
        f"{(e.get('sender') or '').strip()} {(e.get('subject') or '').strip()} {(e.get('snippet') or '').strip()}"
        for e in emails
    ]
    mat = _WORD_VECTORIZER.transform(texts).astype(np.float32, copy=False)
    if word_weight != 1.0:
        mat = mat * math.sqrt(word_weight)
    return mat.tocsr()


def combine_features(
    dense: np.ndarray,
    emails: List[Dict[str, Any]],
    word_weight: float = LABEL_MODEL_WORD_WEIGHT,
):
    """Combine precomputed dense field embeddings with optional hashed word features."""
    if not emails:
        return dense
    if word_weight <= 0.0:
        return dense
    word = build_word_matrix(emails, word_weight=word_weight)
    return sparse.hstack([sparse.csr_matrix(dense), word]).tocsr()


def embed_fields(emails: List[Dict[str, Any]]):
    """Full feature matrix for emails (dense weighted fields + hashed word 1-2grams)."""
    if not emails:
        return np.empty((0, 0), dtype=np.float32)
    dense = embed_dense_fields(emails)
    return combine_features(dense, emails)


def filter_clean_negatives(
    pos_dense: np.ndarray,
    explicit_neg: List[Dict[str, Any]],
    sampled_neg: List[Dict[str, Any]],
    other_label_examples: List[Dict[str, Any]],
    pos_cutoff: float = LABEL_MODEL_NEG_POS_COSINE_CUTOFF,
    other_cutoff: float = LABEL_MODEL_OTHER_LABEL_COSINE_CUTOFF,
) -> Tuple[List[Dict[str, Any]], np.ndarray, Dict[str, int]]:
    """Build cleaner negatives in the weighted dense field cosine space.

    Rules:
      - explicit_neg (user rejections) are NEVER filtered.
      - sampled_neg rows with max cosine > pos_cutoff to any positive are dropped.
      - other_label_examples are deduplicated and kept only if max cosine <= other_cutoff.
    """
    stats = {
        "explicit_negatives_kept": 0,
        "sampled_negatives_kept": 0,
        "sampled_negatives_dropped": 0,
        "other_label_negatives_added": 0,
        "other_label_negatives_dropped": 0,
    }
    kept_emails: List[Dict[str, Any]] = []
    kept_dense_parts: List[np.ndarray] = []
    seen_ids = set()

    # 1. Explicit user rejections: ALWAYS kept unfiltered
    explicit_clean: List[Dict[str, Any]] = []
    for e in explicit_neg:
        eid = (e.get("id") or "").strip()
        if eid and eid in seen_ids:
            continue
        if eid:
            seen_ids.add(eid)
        explicit_clean.append(e)
    if explicit_clean:
        exp_dense = embed_dense_fields(explicit_clean)
        kept_emails.extend(explicit_clean)
        kept_dense_parts.append(exp_dense)
        stats["explicit_negatives_kept"] = len(explicit_clean)

    # 2. Sampled unlabeled negatives: drop any with max cosine > pos_cutoff to a positive
    sampled_clean: List[Dict[str, Any]] = []
    for e in sampled_neg:
        eid = (e.get("id") or "").strip()
        if eid and eid in seen_ids:
            continue
        if eid:
            seen_ids.add(eid)
        sampled_clean.append(e)
    if sampled_clean:
        smp_dense = embed_dense_fields(sampled_clean)
        max_sim = (smp_dense @ pos_dense.T).max(axis=1)
        keep_mask = max_sim <= pos_cutoff
        keep_idx = np.flatnonzero(keep_mask)
        if keep_idx.size == 0 and not kept_emails:
            # Safety fallback so training never fails with 0 negatives
            order = np.argsort(max_sim)
            keep_idx = order[: max(1, min(10, len(sampled_clean)))]
        stats["sampled_negatives_kept"] = int(keep_idx.size)
        stats["sampled_negatives_dropped"] = int(len(sampled_clean) - keep_idx.size)
        if keep_idx.size > 0:
            kept_emails.extend(sampled_clean[int(i)] for i in keep_idx)
            kept_dense_parts.append(smp_dense[keep_idx])

    # 3. Other labels' examples: keep only if max cosine <= other_cutoff
    # Note: cross-label overlap is possible on multi-label emails; other_cutoff guards against poisoning.
    other_clean: List[Dict[str, Any]] = []
    for e in other_label_examples:
        eid = (e.get("id") or "").strip()
        if eid and eid in seen_ids:
            continue
        if eid:
            seen_ids.add(eid)
        other_clean.append(e)
    if other_clean:
        oth_dense = embed_dense_fields(other_clean)
        max_sim_oth = (oth_dense @ pos_dense.T).max(axis=1)
        keep_idx_oth = np.flatnonzero(max_sim_oth <= other_cutoff)
        stats["other_label_negatives_added"] = int(keep_idx_oth.size)
        stats["other_label_negatives_dropped"] = int(len(other_clean) - keep_idx_oth.size)
        if keep_idx_oth.size > 0:
            kept_emails.extend(other_clean[int(i)] for i in keep_idx_oth)
            kept_dense_parts.append(oth_dense[keep_idx_oth])

    if kept_dense_parts:
        neg_dense = np.vstack(kept_dense_parts)
    else:
        neg_dense = np.empty((0, pos_dense.shape[1]), dtype=np.float32)
    return kept_emails, neg_dense, stats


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
        self.negative_stats: Dict[str, int] = {}

    def train(
        self,
        positives: List[Dict[str, Any]],
        negatives: Optional[List[Dict[str, Any]]] = None,
        version: Optional[int] = None,
        explicit_negatives: Optional[List[Dict[str, Any]]] = None,
        sampled_negatives: Optional[List[Dict[str, Any]]] = None,
        other_label_examples: Optional[List[Dict[str, Any]]] = None,
    ) -> "LabelModel":
        if not positives:
            raise ValueError("need at least one positive example")

        pos_ids = {(e.get("id") or "").strip() for e in positives if (e.get("id") or "").strip()}
        pos_dense = embed_dense_fields(list(positives))

        # Backwards compatibility: legacy `negatives` are treated as explicit/unfiltered
        exp_list: List[Dict[str, Any]] = []
        if explicit_negatives:
            exp_list.extend(explicit_negatives)
        if negatives:
            exp_list.extend(negatives)
        exp_list = [e for e in exp_list if (e.get("id") or "").strip() not in pos_ids]

        smp_list = [
            e for e in (sampled_negatives or []) if (e.get("id") or "").strip() not in pos_ids
        ]
        oth_list = [
            e for e in (other_label_examples or []) if (e.get("id") or "").strip() not in pos_ids
        ]

        neg_emails, neg_dense, neg_stats = filter_clean_negatives(
            pos_dense,
            explicit_neg=exp_list,
            sampled_neg=smp_list,
            other_label_examples=oth_list,
        )
        if not neg_emails:
            raise ValueError("need at least one negative example")

        all_emails = list(positives) + neg_emails
        all_dense = np.vstack([pos_dense, neg_dense])
        x = combine_features(all_dense, all_emails)
        y = np.array([1] * len(positives) + [0] * len(neg_emails), dtype=int)
        cw = None if LABEL_MODEL_CLASS_WEIGHT.lower() == "none" else LABEL_MODEL_CLASS_WEIGHT
        self._model = LogisticRegression(
            C=LABEL_MODEL_C,
            class_weight=cw,
            max_iter=LABEL_MODEL_MAX_ITER,
            random_state=LABEL_MODEL_SEED,
        ).fit(x, y)
        self.positive_count = len(positives)
        self.negative_count = len(neg_emails)
        self.negative_stats = neg_stats
        if version is not None:
            self.version = version
        return self

    def predict_with_vectors(
        self,
        emails: List[Dict[str, Any]],
        vectors,
        threshold: float = LABEL_MODEL_THRESHOLD,
    ) -> List[Dict[str, Any]]:
        """Score emails using precomputed feature matrix (embed-once multi-label path)."""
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
