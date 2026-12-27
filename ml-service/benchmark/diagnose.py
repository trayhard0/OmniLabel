"""Diagnostic suite for the zero-shot email classifier on the frozen 250-email set.

Reuses precomputed embeddings and component caching from sweep.py to run 5 diagnostics
around the sweep-selected BEST_CONFIG:
  1. Oracle per-label thresholds (hindsight ceiling, NOT a deployable config)
  2. Score separation (AUC of effective_score, TP/FP/FN/TN mean/median, FN miss buckets)
  3. Prompt richness (few-word vs engineered prompts, for BEST_CONFIG and CURRENT_CONFIG)
  4. Subject vs snippet ablation (subject_weight = 1.0, 0.0, 0.5386)
  5. Error inspection (top 15 FN, top 15 FP, bottom 10 FN by effective_score)

Run from ml-service/ with the venv active:
    python benchmark/diagnose.py
"""

import json
import sys
import time
from pathlib import Path
from typing import Dict, List, Tuple

import numpy as np

# Allow importing sweep.py (same dir) and classifier.py (parent dir)
BENCH_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH_DIR))
sys.path.insert(0, str(BENCH_DIR.parent))

from classifier import (  # noqa: E402
    embed_emails,
    get_category_vector,
    get_negative_vectors,
    get_state_vectors,
)
from sweep import (  # noqa: E402
    CURRENT_CONFIG,
    KNOB_NAMES,
    LABELS,
    CachedComponents,
    micro_metrics,
    predict_matrix,
)

# Best config found by benchmark/sweep.py
BEST_CONFIG: np.ndarray = np.array(
    [
        0.2616,  # threshold
        0.5386,  # subject_weight
        0.2969,  # promo_baseline
        0.1185,  # metadata_promo_weight
        0.0133,  # solicitation_penalty_weight
        0.5466,  # anchor_mask_threshold
        0.3915,  # negative_noise_floor
        0.0026,  # negative_margin
        0.2497,  # affinity_divisor
        0.9754,  # state_bias_scale
    ],
    dtype=np.float64,
)

SUBJECT_WEIGHT_IDX = KNOB_NAMES.index("subject_weight")
THRESHOLD_IDX = KNOB_NAMES.index("threshold")

RICH_PROMPTS: Dict[str, str] = {
    "job applications": (
        "emails about a job application I submitted, application confirmation, "
        "online assessment, interview invitation, offer, or rejection"
    ),
    "school": (
        "emails from my university about classes, assignments, exams, grades, "
        "professors, tuition, and financial aid"
    ),
    "appointments": (
        "emails confirming or reminding me about a scheduled appointment, shift, "
        "or meeting at a specific time"
    ),
    "social media notifications": (
        "notifications from social media platforms about followers, messages, "
        "mentions, comments, and activity on my account"
    ),
    "verification codes": (
        "one-time verification codes, sign-in codes, password reset codes, "
        "and security confirmations"
    ),
    "promotional emails": (
        "promotional marketing emails, sales, coupons, discounts, newsletters, "
        "and advertisements"
    ),
    "job alerts": (
        "job alert emails listing new job postings and openings I have not applied to"
    ),
}


def compute_scores(
    cfg: np.ndarray, cache: CachedComponents
) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Return (effective_score, is_noise, is_match), each shape (L, N).

    Mirrors classifier.classify_with_vectors / sweep.predict_matrix.
    """
    (
        threshold,
        subject_weight,
        promo_baseline,
        metadata_promo_weight,
        solicitation_penalty_weight,
        anchor_mask_threshold,
        negative_noise_floor,
        negative_margin,
        affinity_divisor,
        state_bias_scale,
    ) = cfg
    snippet_weight = 1.0 - subject_weight

    affinity_delta = np.clip(
        (cache.promo_affinities - promo_baseline) / affinity_divisor,
        -1.0,
        1.0,
    )
    raw_sims = (subject_weight * cache.subj_sims) + (snippet_weight * cache.snippet_sims)
    meta_adj = metadata_promo_weight * affinity_delta[:, None] * cache.is_promotional[None, :]

    neg_state_mask = (cache.is_promotional & (cache.state_biases < 0))[None, :]
    state_mag = np.minimum(
        solicitation_penalty_weight, (-cache.state_biases) * state_bias_scale
    )[None, :]
    state_adj = np.where(neg_state_mask, affinity_delta[:, None] * state_mag, 0.0)

    effective_score = raw_sims + meta_adj + state_adj

    active_mask = cache.anchor_affinities < anchor_mask_threshold
    has_active_neg = active_mask.any(axis=1)
    masked_negs = np.where(
        active_mask[:, :, None], cache.neg_max_per_anchor[None, :, :], -np.inf
    )
    max_negs = np.where(has_active_neg[:, None], masked_negs.max(axis=1), 0.0)

    is_noise = (
        has_active_neg[:, None]
        & (max_negs >= negative_noise_floor)
        & (max_negs >= effective_score + negative_margin)
    )
    is_match = (effective_score >= threshold) & (~is_noise)
    return effective_score, is_noise, is_match


def build_cache_for_prompts(
    prompts: List[str],
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    neg_vecs: np.ndarray,
    v_promo: np.ndarray,
    state_biases: np.ndarray,
    neg_max_per_anchor: np.ndarray,
    is_promotional: np.ndarray,
    truth: np.ndarray,
) -> CachedComponents:
    """Build CachedComponents using pre-embedded emails and new label prompt vectors."""
    cat_vecs = np.stack([get_category_vector(p) for p in prompts], axis=0)
    return CachedComponents(
        subj_sims=cat_vecs @ subj_vecs.T,
        snippet_sims=cat_vecs @ snippet_vecs.T,
        state_biases=state_biases,
        neg_max_per_anchor=neg_max_per_anchor,
        anchor_affinities=cat_vecs @ neg_vecs.T,
        promo_affinities=cat_vecs @ v_promo,
        is_promotional=is_promotional,
        truth=truth,
    )


def roc_auc(scores: np.ndarray, labels: np.ndarray) -> float:
    """Exact ROC AUC via Mann-Whitney U statistic with average ranks for ties."""
    pos_mask = labels.astype(bool)
    n_pos = int(np.count_nonzero(pos_mask))
    n_neg = int(labels.size - n_pos)
    if n_pos == 0 or n_neg == 0:
        return float("nan")

    order = np.argsort(scores, kind="mergesort")
    sorted_scores = scores[order]
    ranks = np.empty(scores.size, dtype=np.float64)

    i = 0
    while i < scores.size:
        j = i
        while j + 1 < scores.size and sorted_scores[j + 1] == sorted_scores[i]:
            j += 1
        avg_rank = 0.5 * (i + j) + 1.0  # 1-based average rank for ties
        ranks[order[i : j + 1]] = avg_rank
        i = j + 1

    pos_rank_sum = ranks[pos_mask].sum()
    u_stat = pos_rank_sum - (n_pos * (n_pos + 1) / 2.0)
    return float(u_stat / (n_pos * n_neg))


def fmt_stat(values: np.ndarray) -> str:
    if values.size == 0:
        return "   n/a"
    return f"{float(np.mean(values)):6.3f}"


def fmt_pair(values: np.ndarray) -> str:
    if values.size == 0:
        return "   n/a /    n/a"
    return f"{float(np.mean(values)):6.3f} / {float(np.median(values)):6.3f}"


def trunc(text: str, limit: int) -> str:
    clean = " ".join((text or "").split())
    if len(clean) <= limit:
        return clean
    return clean[: limit - 3] + "..."


def print_label_metrics_table(title: str, preds: np.ndarray, truth: np.ndarray) -> Dict[str, float]:
    print(f"\n{title}")
    print(f"{'label':28s} {'P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s} {'TP':>4s} {'FP':>4s} {'FN':>4s}")
    print("-" * 71)
    for i, label in enumerate(LABELS):
        m = micro_metrics(preds[i : i + 1], truth[i : i + 1])
        print(
            f"{label:28s} {m['p']:6.3f} {m['r']:6.3f} {m['f1']:6.3f} {m['f05']:6.3f}"
            f" {m['tp']:4d} {m['fp']:4d} {m['fn']:4d}"
        )
    overall = micro_metrics(preds, truth)
    print("-" * 71)
    print(
        f"{'OVERALL (micro)':28s} {overall['p']:6.3f} {overall['r']:6.3f}"
        f" {overall['f1']:6.3f} {overall['f05']:6.3f}"
        f" {overall['tp']:4d} {overall['fp']:4d} {overall['fn']:4d}"
    )
    return overall


def run_diagnostic_1_oracle_thresholds(cache: CachedComponents) -> None:
    print("\n" + "=" * 96)
    print("1. ORACLE PER-LABEL THRESHOLDS  [HINDSIGHT CEILING ONLY — NOT A CONFIG]")
    print("=" * 96)

    eff_scores, is_noise, best_preds = compute_scores(BEST_CONFIG, cache)
    base_thr = float(BEST_CONFIG[THRESHOLD_IDX])
    thr_grid = np.arange(0.05, 0.5001, 0.005)

    oracle_f1_preds = np.zeros_like(cache.truth)
    oracle_f05_preds = np.zeros_like(cache.truth)

    print(
        f"{'label':26s} | {'t_F1':>5s} {'t_F.5':>5s} |"
        f" {'@F1 P':>6s} {'R':>6s} {'F1':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s} |"
        f" {'@base P':>7s} {'R':>6s} {'F1':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s}"
    )
    print("-" * 116)

    for i, label in enumerate(LABELS):
        y_true = cache.truth[i : i + 1]
        scores_i = eff_scores[i : i + 1]
        noise_i = is_noise[i : i + 1]

        best_f1, best_f1_t, best_f1_m, best_f1_p = -1.0, base_thr, None, None
        best_f05, best_f05_t, best_f05_p = -1.0, base_thr, None

        for t in thr_grid:
            p_t = (scores_i >= t) & (~noise_i)
            m = micro_metrics(p_t, y_true)
            if m["f1"] > best_f1:
                best_f1, best_f1_t, best_f1_m, best_f1_p = m["f1"], float(t), m, p_t
            if m["f05"] > best_f05:
                best_f05, best_f05_t, best_f05_p = m["f05"], float(t), p_t

        oracle_f1_preds[i] = best_f1_p[0]
        oracle_f05_preds[i] = best_f05_p[0]
        bm = micro_metrics(best_preds[i : i + 1], y_true)

        print(
            f"{label:26s} | {best_f1_t:5.3f} {best_f05_t:5.3f} |"
            f" {best_f1_m['p']:6.3f} {best_f1_m['r']:6.3f} {best_f1_m['f1']:6.3f}"
            f" {best_f1_m['tp']:3d} {best_f1_m['fp']:3d} {best_f1_m['fn']:3d} |"
            f" {bm['p']:7.3f} {bm['r']:6.3f} {bm['f1']:6.3f}"
            f" {bm['tp']:3d} {bm['fp']:3d} {bm['fn']:3d}"
        )

    m_base = micro_metrics(best_preds, cache.truth)
    m_of1 = micro_metrics(oracle_f1_preds, cache.truth)
    m_of05 = micro_metrics(oracle_f05_preds, cache.truth)
    print("-" * 116)
    print(
        f"COMBINED MICRO @ best({base_thr:.4f}):   "
        f"P {m_base['p']:.3f}  R {m_base['r']:.3f}  F1 {m_base['f1']:.3f}  F0.5 {m_base['f05']:.4f}  "
        f"(TP {m_base['tp']} FP {m_base['fp']} FN {m_base['fn']})"
    )
    print(
        f"COMBINED MICRO @ oracle F1 thr:  "
        f"P {m_of1['p']:.3f}  R {m_of1['r']:.3f}  F1 {m_of1['f1']:.3f}  F0.5 {m_of1['f05']:.4f}  "
        f"(TP {m_of1['tp']} FP {m_of1['fp']} FN {m_of1['fn']})  [CEILING]"
    )
    print(
        f"COMBINED MICRO @ oracle F0.5 thr:"
        f"P {m_of05['p']:.3f}  R {m_of05['r']:.3f}  F1 {m_of05['f1']:.3f}  F0.5 {m_of05['f05']:.4f}  "
        f"(TP {m_of05['tp']} FP {m_of05['fp']} FN {m_of05['fn']})  [CEILING]"
    )


def run_diagnostic_2_score_separation(cache: CachedComponents) -> None:
    print("\n" + "=" * 96)
    print("2. SCORE SEPARATION  (AUC on pre-threshold, pre-noise-veto effective_score at BEST_CONFIG)")
    print("=" * 96)

    eff_scores, is_noise, preds = compute_scores(BEST_CONFIG, cache)
    thr = float(BEST_CONFIG[THRESHOLD_IDX])

    print(
        f"{'label':26s} {'AUC':>6s} | {'TP mean/med':>15s} | {'FP mean/med':>15s}"
        f" | {'FN mean/med':>15s} | {'TN mean/med':>15s} | {'FN<-.03':>7s} {'FN<.10':>6s} {'vetoed':>6s}"
    )
    print("-" * 124)

    total_near = total_invis = total_vetoed = 0
    for i, label in enumerate(LABELS):
        s = eff_scores[i]
        y = cache.truth[i]
        p = preds[i]
        n = is_noise[i]

        tp_s = s[y & p]
        fp_s = s[(~y) & p]
        fn_mask = y & (~p)
        fn_s = s[fn_mask]
        tn_s = s[(~y) & (~p)]

        auc = roc_auc(s, y)
        near_miss = int(np.count_nonzero(fn_mask & (s >= thr - 0.03) & (s < thr)))
        invisible = int(np.count_nonzero(fn_mask & (s < 0.10)))
        vetoed = int(np.count_nonzero(fn_mask & (s >= thr) & n))
        total_near += near_miss
        total_invis += invisible
        total_vetoed += vetoed

        print(
            f"{label:26s} {auc:6.3f} | {fmt_pair(tp_s)} | {fmt_pair(fp_s)}"
            f" | {fmt_pair(fn_s)} | {fmt_pair(tn_s)} | {near_miss:7d} {invisible:6d} {vetoed:6d}"
        )

    print("-" * 124)
    print(
        f"TOTAL FNs: near misses (within 0.03 below {thr:.4f}) = {total_near}, "
        f"invisible (effective_score < 0.10) = {total_invis}, "
        f"noise-vetoed (>= {thr:.4f}) = {total_vetoed}"
    )


def run_diagnostic_3_prompt_richness(
    few_cache: CachedComponents,
    rich_cache: CachedComponents,
) -> None:
    print("\n" + "=" * 96)
    print("3. PROMPT RICHNESS  (few-word vs engineered prompts; promo affinity & anchor mask recomputed)")
    print("=" * 96)

    for cfg_name, cfg in [("BEST_CONFIG", BEST_CONFIG), ("CURRENT_CONFIG", CURRENT_CONFIG)]:
        p_few = predict_matrix(cfg, few_cache)
        p_rich = predict_matrix(cfg, rich_cache)
        print(f"\n--- {cfg_name} ---")
        print(
            f"{'label':26s} | {'FEW P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s}"
            f" | {'RICH P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s} | {'dF1':>6s} {'dF0.5':>6s}"
        )
        print("-" * 102)
        for i, label in enumerate(LABELS):
            mf = micro_metrics(p_few[i : i + 1], few_cache.truth[i : i + 1])
            mr = micro_metrics(p_rich[i : i + 1], rich_cache.truth[i : i + 1])
            print(
                f"{label:26s} | {mf['p']:6.3f} {mf['r']:6.3f} {mf['f1']:6.3f} {mf['f05']:6.3f}"
                f" | {mr['p']:6.3f} {mr['r']:6.3f} {mr['f1']:6.3f} {mr['f05']:6.3f}"
                f" | {mr['f1'] - mf['f1']:+6.3f} {mr['f05'] - mf['f05']:+6.3f}"
            )
        of = micro_metrics(p_few, few_cache.truth)
        or_ = micro_metrics(p_rich, rich_cache.truth)
        print("-" * 102)
        print(
            f"{'OVERALL (micro)':26s} | {of['p']:6.3f} {of['r']:6.3f} {of['f1']:6.3f} {of['f05']:6.3f}"
            f" | {or_['p']:6.3f} {or_['r']:6.3f} {or_['f1']:6.3f} {or_['f05']:6.3f}"
            f" | {or_['f1'] - of['f1']:+6.3f} {or_['f05'] - of['f05']:+6.3f}"
        )


def run_diagnostic_4_subject_vs_snippet(cache: CachedComponents) -> None:
    print("\n" + "=" * 96)
    print("4. SUBJECT VS SNIPPET ABLATION  (all other knobs fixed at BEST_CONFIG)")
    print("=" * 96)

    weights = [
        ("subject_weight = 1.0000 (subject only)", 1.0),
        ("subject_weight = 0.0000 (snippet only)", 0.0),
        (
            f"subject_weight = {BEST_CONFIG[SUBJECT_WEIGHT_IDX]:.4f} (best)",
            float(BEST_CONFIG[SUBJECT_WEIGHT_IDX]),
        ),
    ]
    for title, w_subj in weights:
        cfg = BEST_CONFIG.copy()
        cfg[SUBJECT_WEIGHT_IDX] = w_subj
        preds = predict_matrix(cfg, cache)
        print_label_metrics_table(title, preds, cache.truth)


def run_diagnostic_5_error_inspection(emails: List[dict], cache: CachedComponents) -> None:
    print("\n" + "=" * 96)
    print("5. ERROR INSPECTION  (at BEST_CONFIG)")
    print("=" * 96)

    eff_scores, is_noise, preds = compute_scores(BEST_CONFIG, cache)

    fns: List[Tuple[float, str, str, str, bool]] = []
    fps: List[Tuple[float, str, str, str]] = []
    for i, label in enumerate(LABELS):
        for j, email in enumerate(emails):
            score = float(eff_scores[i, j])
            sender = email.get("sender") or ""
            subject = trunc(email.get("subject") or "", 80)
            truth = bool(cache.truth[i, j])
            pred = bool(preds[i, j])
            if truth and not pred:
                fns.append((score, label, sender, subject, bool(is_noise[i, j])))
            elif not truth and pred:
                fps.append((score, label, sender, subject))

    fns_desc = sorted(fns, key=lambda x: x[0], reverse=True)
    fps_desc = sorted(fps, key=lambda x: x[0], reverse=True)
    fns_asc = sorted(fns, key=lambda x: x[0])

    print("\n--- Top 15 FALSE NEGATIVES (highest effective_score) ---")
    for score, label, sender, subject, vetoed in fns_desc[:15]:
        tag = " [noise-veto]" if vetoed and score >= BEST_CONFIG[THRESHOLD_IDX] else ""
        print(f"  {score:+.4f}  {label:26s} | {trunc(sender, 36):36s} | {subject}{tag}")

    print("\n--- Top 15 FALSE POSITIVES (highest effective_score) ---")
    for score, label, sender, subject in fps_desc[:15]:
        print(f"  {score:+.4f}  {label:26s} | {trunc(sender, 36):36s} | {subject}")

    print("\n--- Bottom 10 FALSE NEGATIVES (lowest effective_score) ---")
    for score, label, sender, subject, _ in fns_asc[:10]:
        print(f"  {score:+.4f}  {label:26s} | {trunc(sender, 36):36s} | {subject}")


def main() -> None:
    t0 = time.perf_counter()
    dataset_path = BENCH_DIR / "frozen_emails.json"
    emails = json.loads(dataset_path.read_text(encoding="utf-8"))
    print(f"DIAGNOSE: {len(emails)} frozen emails, {len(LABELS)} labels")
    print(f"BEST_CONFIG: {dict(zip(KNOB_NAMES, [round(float(x), 4) for x in BEST_CONFIG]))}")

    # Embed emails and universal anchors once; reuse across all 5 diagnostics
    subj_vecs, snippet_vecs = embed_emails(emails)
    neg_vecs = get_negative_vectors()
    v_promo, v_completed = get_state_vectors()

    state_biases = (subj_vecs @ v_completed) - (subj_vecs @ v_promo)
    neg_max_per_anchor = np.maximum(neg_vecs @ subj_vecs.T, neg_vecs @ snippet_vecs.T)
    is_promotional = np.array(
        [bool(e.get("is_promotional", False)) for e in emails], dtype=bool
    )
    truth = np.array(
        [[label in e["labels"] for e in emails] for label in LABELS], dtype=bool
    )

    few_cache = build_cache_for_prompts(
        LABELS,
        subj_vecs,
        snippet_vecs,
        neg_vecs,
        v_promo,
        state_biases,
        neg_max_per_anchor,
        is_promotional,
        truth,
    )
    rich_prompt_list = [RICH_PROMPTS[label] for label in LABELS]
    rich_cache = build_cache_for_prompts(
        rich_prompt_list,
        subj_vecs,
        snippet_vecs,
        neg_vecs,
        v_promo,
        state_biases,
        neg_max_per_anchor,
        is_promotional,
        truth,
    )

    run_diagnostic_1_oracle_thresholds(few_cache)
    run_diagnostic_2_score_separation(few_cache)
    run_diagnostic_3_prompt_richness(few_cache, rich_cache)
    run_diagnostic_4_subject_vs_snippet(few_cache)
    run_diagnostic_5_error_inspection(emails, few_cache)

    elapsed = time.perf_counter() - t0
    print(f"\nTotal runtime: {elapsed:.2f}s")


if __name__ == "__main__":
    main()
