import time
import numpy as np
from typing import Tuple, Dict, Any, List
from embedder import get_embedder
from config import (
    SEMANTIC_MATCH_THRESHOLD,
    SUBJECT_WEIGHT,
    BODY_WEIGHT,
    NEGATIVE_NOISE_FLOOR,
    NEGATIVE_MARGIN,
    PROMOTIONAL_AFFINITY_BASELINE,
    METADATA_PROMO_WEIGHT,
    SOLICITATION_PENALTY_WEIGHT,
    ANCHOR_MASK_THRESHOLD,
)

_PROMPT_EMBEDDINGS: Dict[str, np.ndarray] = {}
_NEGATIVE_VECTORS: np.ndarray = None
_PROMO_PROFILE_VEC: np.ndarray = None
_COMPLETED_PROFILE_VEC: np.ndarray = None
_SOLICITATION_PROFILE_VEC: np.ndarray = None

# Pragmatic functional profiles
PROMO_PROFILE = (
    "commercial promotional marketing retail sale discount coupon deals shopping offer newsletter advertisement flyer"
)
ACTION_COMPLETED_PROFILE = (
    "confirmed completed received status update submitted processed fulfilled arrived scheduled receipt invoice delivery"
)
SOLICITATION_PROFILE = (
    "commercial promotional advertisement, flash sale discount coupon, clearance sale, promo code, shopping deals, limited time offer, shop now, earn rewards points"
)

# Universal Negative Anchors targeting ubiquitous email noise
UNIVERSAL_NEGATIVE_ANCHORS = [
    # 1. Commercial marketing, sales, promo codes & shopping discounts
    "unsolicited promotional advertisement, commercial marketing campaign, flash sale discount coupon, clearance sale, promo code, shopping deals, limited time offer, shop now",
    # 2. Automated newsletters & social media roundups
    "automated newsletter digest, weekly roundup summary, daily email digest, recommended articles to read, trending community posts, people you may know",
    # 3. Automated job search feeds & daily vacancy alerts (distinguishes feeds from real applications)
    "daily job alert newsletter feed, automated job recommendations digest, new job postings matching your alert, daily jobs summary email, view open vacancies on job board",
    # 4. Security & OTP blasts
    "two-factor authentication security code, one-time passcode login verification, password reset instructions"
]

def get_negative_vectors() -> np.ndarray:
    global _NEGATIVE_VECTORS
    if _NEGATIVE_VECTORS is None:
        embedder = get_embedder()
        _NEGATIVE_VECTORS = embedder.encode(UNIVERSAL_NEGATIVE_ANCHORS)
    return _NEGATIVE_VECTORS

def get_state_vectors() -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    global _PROMO_PROFILE_VEC, _COMPLETED_PROFILE_VEC, _SOLICITATION_PROFILE_VEC
    if _PROMO_PROFILE_VEC is None:
        embedder = get_embedder()
        profiles = [PROMO_PROFILE, ACTION_COMPLETED_PROFILE, SOLICITATION_PROFILE]
        vecs = embedder.encode(profiles)
        _PROMO_PROFILE_VEC = vecs[0].flatten()
        _COMPLETED_PROFILE_VEC = vecs[1].flatten()
        _SOLICITATION_PROFILE_VEC = vecs[2].flatten()
    return _PROMO_PROFILE_VEC, _COMPLETED_PROFILE_VEC, _SOLICITATION_PROFILE_VEC

def get_category_vector(category_prompt: str) -> np.ndarray:
    if category_prompt not in _PROMPT_EMBEDDINGS:
        embedder = get_embedder()
        _PROMPT_EMBEDDINGS[category_prompt] = embedder.encode(category_prompt).flatten()
    return _PROMPT_EMBEDDINGS[category_prompt]

def classify_batch(
    category_prompt: str,
    emails: List[Dict[str, Any]],
    w_subj: float = SUBJECT_WEIGHT,
    w_body: float = BODY_WEIGHT
) -> Tuple[List[Dict[str, Any]], int]:
    """
    Vectorized multi-anchor classification across candidate emails with:
    1. Single-pass PyTorch encoding for fast tensor throughput.
    2. Dynamic Metadata Affinity (scales with category commercial affinity alpha).
    3. Pragmatic State Projection (completed event vs prospective solicitation).
    4. Dynamic Negative Anchor Masking (preserves intentional promo/coupon categories).
    5. Full multi-category independence (no cross-category competition).
    """
    if not emails:
        return [], 0

    batch_start = time.time()
    embedder = get_embedder()
    cat_vec = get_category_vector(category_prompt)
    neg_vecs = get_negative_vectors() # shape (num_neg, D)
    v_promo, v_completed, v_solicitation = get_state_vectors()

    # Dynamic commercial affinity alpha for the category prompt
    promo_affinity = float(cat_vec @ v_promo)
    affinity_delta = float(np.clip((promo_affinity - PROMOTIONAL_AFFINITY_BASELINE) / 0.15, -1.0, 1.0))

    # Dynamic negative anchor masking:
    # If the user's category specifically intends to collect content in an anchor's domain
    # (e.g. Coupons & Deals overlaps with commercial marketing anchor), mask it out so it isn't penalized.
    anchor_affinities = neg_vecs @ cat_vec
    active_mask = anchor_affinities < ANCHOR_MASK_THRESHOLD
    has_active_neg = bool(np.any(active_mask))
    active_neg_vecs = neg_vecs[active_mask] if has_active_neg else None

    # 1. Prepare texts for vectorized encoding
    subj_texts = []
    body_texts = []
    for e in emails:
        sender = (e.get("sender") or "").strip()
        subject = (e.get("subject") or "").strip()
        snippet = (e.get("snippet") or "").strip()

        # Include sender in subject text for sender authority context
        if sender and subject:
            s_text = f"{sender} - {subject}"
        elif subject:
            s_text = subject
        elif sender:
            s_text = sender
        else:
            s_text = "Empty subject"

        subj_texts.append(s_text)
        body_texts.append(snippet if snippet else s_text)

    # 2. Batch vectorization (combined in a single PyTorch forward pass)
    n = len(emails)
    combined_texts = subj_texts + body_texts
    combined_vecs = embedder.encode(combined_texts) # shape (2N, D)
    subj_vecs = combined_vecs[:n]
    body_vecs = combined_vecs[n:]

    # 3. Vectorized positive similarities via dot product
    s_subjs = subj_vecs @ cat_vec          # shape (N,)
    s_bodys = body_vecs @ cat_vec          # shape (N,)
    raw_sims = (w_subj * s_subjs) + (w_body * s_bodys) # shape (N,)

    # 4. Pragmatic state projection (Completed vs Solicitation)
    s_comp = subj_vecs @ v_completed
    s_sol = subj_vecs @ v_solicitation
    state_biases = s_comp - s_sol          # shape (N,)

    # 5. Active negative anchor checks
    if has_active_neg:
        neg_subj_matrix = subj_vecs @ active_neg_vecs.T  # shape (N, active_M)
        neg_body_matrix = body_vecs @ active_neg_vecs.T
        max_negs = np.maximum(
            neg_subj_matrix.max(axis=1),
            neg_body_matrix.max(axis=1)
        ) # shape (N,)
    else:
        max_negs = np.zeros(n, dtype=np.float32)

    batch_latency_ms = max(1, int((time.time() - batch_start) * 1000))
    per_item_latency = round(batch_latency_ms / len(emails), 1)

    # 6. Synthesize decisions dynamically
    results = []
    for i, e in enumerate(emails):
        raw_sim = float(raw_sims[i])
        max_neg = float(max_negs[i])
        state_bias = float(state_biases[i])
        is_promotional = bool(e.get("is_promotional", False))

        # Dynamic adjustments:
        # 1. Promotional metadata (Gmail CATEGORY_PROMOTIONS):
        # - In non-promotional categories (affinity_delta < 0, e.g. Orders, Job Apps), apply discount
        # - In promotional categories (affinity_delta > 0, e.g. Coupons, Deals), apply positive boost
        # Non-promotional emails (real jobs, bank alerts, receipts) get ZERO penalty.
        if is_promotional:
            meta_adj = METADATA_PROMO_WEIGHT if affinity_delta > 0 else -METADATA_PROMO_WEIGHT
        else:
            meta_adj = 0.0

        # 2. Pragmatic state bias (Completed vs Solicitation offer):
        # Only applies a minor offset if an email is already marked promotional
        state_adj = 0.0
        if is_promotional:
            if affinity_delta < 0 and state_bias < 0:
                state_adj = -min(SOLICITATION_PENALTY_WEIGHT, -state_bias * 0.4)
            elif affinity_delta > 0 and state_bias < 0:
                state_adj = min(SOLICITATION_PENALTY_WEIGHT, -state_bias * 0.4)

        effective_score = raw_sim + meta_adj + state_adj

        # Negative noise filter rule:
        # Triggers only if an unmasked negative anchor heavily dominates
        is_noise = False
        if has_active_neg:
            is_noise = bool((max_neg >= NEGATIVE_NOISE_FLOOR) and (max_neg >= effective_score + NEGATIVE_MARGIN))

        is_match = bool((effective_score >= SEMANTIC_MATCH_THRESHOLD) and not is_noise)

        # Confidence calibration (0.05 to 0.99)
        if is_match:
            conf = round(min(0.99, 0.50 + ((effective_score - SEMANTIC_MATCH_THRESHOLD) / 0.40) * 0.49), 2)
        elif is_noise:
            conf = round(max(0.05, 0.35 - (max_neg - effective_score) * 0.30), 2)
        else:
            norm_sim = max(0.0, effective_score)
            threshold_denom = max(SEMANTIC_MATCH_THRESHOLD, 0.01)
            conf = round(max(0.05, (norm_sim / threshold_denom) * 0.49), 2)

        results.append({
            "id": e.get("id", f"item-{i}"),
            "is_match": is_match,
            "confidence": conf,
            "raw_similarity": round(raw_sim, 4),
            "negative_similarity": round(max_neg, 4),
            "is_noise": is_noise,
            "promo_affinity": round(promo_affinity, 4),
            "state_bias": round(state_bias, 4),
            "source": "sentence-transformer",
            "latency_ms": per_item_latency
        })

    return results, batch_latency_ms

def zero_shot_predict(
    category_prompt: str,
    sender: str = "",
    subject: str = "",
    snippet: str = "",
    is_promotional: bool = False
) -> Tuple[bool, float, str, float]:
    """Single-item helper that uses the multi-anchor engine."""
    results, _ = classify_batch(
        category_prompt,
        [{"id": "single", "sender": sender, "subject": subject, "snippet": snippet, "is_promotional": is_promotional}]
    )
    res = results[0]
    return res["is_match"], res["confidence"], res["source"], res["latency_ms"]
