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

def embed_emails(emails: List[Dict[str, Any]]):
    """Embed subject and snippet texts once. Returns (subj_vecs, body_vecs)."""
    embedder = get_embedder()
    subj_texts = []
    body_texts = []
    for e in emails:
        sender = (e.get("sender") or "").strip()
        subject = (e.get("subject") or "").strip()
        snippet = (e.get("snippet") or "").strip()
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
    n = len(emails)
    combined_vecs = embedder.encode(subj_texts + body_texts)
    return combined_vecs[:n], combined_vecs[n:]


def classify_with_vectors(
    category_prompt: str,
    emails: List[Dict[str, Any]],
    subj_vecs: np.ndarray,
    body_vecs: np.ndarray,
    w_subj: float = SUBJECT_WEIGHT,
    w_body: float = BODY_WEIGHT
) -> List[Dict[str, Any]]:
    """Score pre-embedded emails against one label. No embedding happens here."""
    cat_vec = get_category_vector(category_prompt)
    neg_vecs = get_negative_vectors()
    v_promo, v_completed, v_solicitation = get_state_vectors()

    promo_affinity = float(cat_vec @ v_promo)
    affinity_delta = float(np.clip((promo_affinity - PROMOTIONAL_AFFINITY_BASELINE) / 0.15, -1.0, 1.0))

    anchor_affinities = neg_vecs @ cat_vec
    active_mask = anchor_affinities < ANCHOR_MASK_THRESHOLD
    has_active_neg = bool(np.any(active_mask))
    active_neg_vecs = neg_vecs[active_mask] if has_active_neg else None

    n = len(emails)
    raw_sims = (w_subj * (subj_vecs @ cat_vec)) + (w_body * (body_vecs @ cat_vec))
    state_biases = (subj_vecs @ v_completed) - (subj_vecs @ v_solicitation)

    if has_active_neg:
        max_negs = np.maximum(
            (subj_vecs @ active_neg_vecs.T).max(axis=1),
            (body_vecs @ active_neg_vecs.T).max(axis=1)
        )
    else:
        max_negs = np.zeros(n, dtype=np.float32)

    results = []
    for i, e in enumerate(emails):
        raw_sim = float(raw_sims[i])
        max_neg = float(max_negs[i])
        state_bias = float(state_biases[i])
        is_promotional = bool(e.get("is_promotional", False))

        if is_promotional:
            meta_adj = METADATA_PROMO_WEIGHT if affinity_delta > 0 else -METADATA_PROMO_WEIGHT
        else:
            meta_adj = 0.0

        state_adj = 0.0
        if is_promotional:
            if affinity_delta < 0 and state_bias < 0:
                state_adj = -min(SOLICITATION_PENALTY_WEIGHT, -state_bias * 0.4)
            elif affinity_delta > 0 and state_bias < 0:
                state_adj = min(SOLICITATION_PENALTY_WEIGHT, -state_bias * 0.4)

        effective_score = raw_sim + meta_adj + state_adj

        is_noise = False
        if has_active_neg:
            is_noise = bool((max_neg >= NEGATIVE_NOISE_FLOOR) and (max_neg >= effective_score + NEGATIVE_MARGIN))

        is_match = bool((effective_score >= SEMANTIC_MATCH_THRESHOLD) and not is_noise)

        results.append({
            "id": e.get("id", f"item-{i}"),
            "is_match": is_match,
            "effective_score": round(effective_score, 4),
            "raw_similarity": round(raw_sim, 4),
            "negative_similarity": round(max_neg, 4),
            "is_noise": is_noise,
            "promo_affinity": round(promo_affinity, 4),
            "state_bias": round(state_bias, 4),
        })

    return results


def classify_batch(
    category_prompt: str,
    emails: List[Dict[str, Any]],
    w_subj: float = SUBJECT_WEIGHT,
    w_body: float = BODY_WEIGHT
) -> List[Dict[str, Any]]:
    """One label against many emails. Embeds the emails, then scores."""
    if not emails:
        return []
    subj_vecs, body_vecs = embed_emails(emails)
    return classify_with_vectors(category_prompt, emails, subj_vecs, body_vecs, w_subj, w_body)


def classify_labels(
    category_prompts: List[str],
    emails: List[Dict[str, Any]],
    w_subj: float = SUBJECT_WEIGHT,
    w_body: float = BODY_WEIGHT
) -> Dict[str, List[Dict[str, Any]]]:
    """Many labels against many emails. Embeds the emails ONCE, scores each label."""
    if not emails:
        return {prompt: [] for prompt in category_prompts}
    subj_vecs, body_vecs = embed_emails(emails)
    return {
        prompt: classify_with_vectors(prompt, emails, subj_vecs, body_vecs, w_subj, w_body)
        for prompt in category_prompts
    }


def zero_shot_predict(
    category_prompt: str,
    sender: str = "",
    subject: str = "",
    snippet: str = "",
    is_promotional: bool = False
) -> bool:
    """Single-item helper that uses the multi-anchor engine."""
    results = classify_batch(
        category_prompt,
        [{"id": "single", "sender": sender, "subject": subject, "snippet": snippet, "is_promotional": is_promotional}]
    )
    res = results[0]
    return res["is_match"]
