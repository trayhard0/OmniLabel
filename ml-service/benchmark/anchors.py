"""Example-anchor, field-weight, and sender-memory experiments on the frozen 250-email set.

Uses the same deterministic stratified 175 tuning / 75 holdout split (seed 42) as sweep.py.
All anchors, sender sets, and thresholds are derived strictly from the tuning split and
evaluated on the holdout split (baselines from current config and sweep best config are
evaluated on the same holdout for comparison).

Field embedding fallback:
  Each email is embedded separately for sender alone, subject alone, and snippet alone.
  If a field is empty, it falls back to the email's subject text (or "Empty subject" if
  the subject is also empty).

Run from ml-service/ with the venv active:
    python benchmark/anchors.py
"""

import json
import sys
import time
from pathlib import Path
from typing import Dict, List, Set, Tuple

import numpy as np

# Allow importing sweep.py (same dir) and classifier.py (parent dir)
BENCH_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH_DIR))
sys.path.insert(0, str(BENCH_DIR.parent))

from classifier import get_category_vector  # noqa: E402
from embedder import get_embedder  # noqa: E402
from sweep import (  # noqa: E402
    CURRENT_CONFIG,
    LABELS,
    SEED,
    TUNE_SIZE,
    build_cache,
    micro_metrics,
    predict_matrix,
    stratified_split,
)

# Best config found by benchmark/sweep.py (for holdout baseline comparison)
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

# Current classifier raw similarity weights (used in prompt+anchor combination)
CURRENT_RAW_SUBJ_W = 0.60
CURRENT_RAW_SNIP_W = 0.40

K_VALUES = [1, 3, 5, 10]
SENDER_BONUSES = [0.0, 0.05, 0.10, 0.20]
SENDER_WEIGHT_GRID = [0.0, 0.1, 0.2, 0.3, 0.4, 0.5]
SUBJECT_WEIGHT_GRID = [0.0, 0.2, 0.3, 0.4, 0.5, 0.6, 0.8]
PLAIN_SPLIT = (0.0, 0.54, 0.46)  # (sender, subject, snippet)

THR_GRID = np.linspace(0.0, 1.0, 201)


def l2_normalize_rows(mat: np.ndarray) -> np.ndarray:
    norms = np.linalg.norm(mat, axis=1, keepdims=True)
    return mat / np.maximum(norms, 1e-12)


def l2_normalize_vec(vec: np.ndarray) -> np.ndarray:
    norm = float(np.linalg.norm(vec))
    return vec / max(norm, 1e-12)


def embed_fields(
    emails: List[dict],
) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Embed sender alone, subject alone, and snippet alone once per email.

    Empty fields fall back to the subject text (or 'Empty subject' if subject is empty).
    Returns three (N, D) float arrays: (sender_vecs, subj_vecs, snippet_vecs).
    """
    sender_texts: List[str] = []
    subj_texts: List[str] = []
    snippet_texts: List[str] = []

    for e in emails:
        subject = (e.get("subject") or "").strip()
        fallback = subject if subject else "Empty subject"
        sender = (e.get("sender") or "").strip()
        snippet = (e.get("snippet") or "").strip()

        sender_texts.append(sender if sender else fallback)
        subj_texts.append(fallback)
        snippet_texts.append(snippet if snippet else fallback)

    n = len(emails)
    embedder = get_embedder()
    all_vecs = embedder.encode(sender_texts + subj_texts + snippet_texts)
    return (
        l2_normalize_rows(all_vecs[:n]),
        l2_normalize_rows(all_vecs[n : 2 * n]),
        l2_normalize_rows(all_vecs[2 * n :]),
    )


def tune_thresholds_f05(
    scores: np.ndarray,
    truth: np.ndarray,
    valid_mask: np.ndarray | None = None,
) -> np.ndarray:
    """Choose per-label threshold maximizing F0.5 on tuning set (optional per-label mask)."""
    n_labels = scores.shape[0]
    thresholds = np.zeros(n_labels, dtype=np.float64)
    for l_idx in range(n_labels):
        if valid_mask is not None:
            s = scores[l_idx, valid_mask[l_idx]]
            y = truth[l_idx, valid_mask[l_idx]]
        else:
            s = scores[l_idx]
            y = truth[l_idx]

        best_f05 = -1.0
        best_thr = 0.5
        for t in THR_GRID:
            pred = s >= t
            tp = int(np.count_nonzero(pred & y))
            fp = int(np.count_nonzero(pred & (~y)))
            fn = int(np.count_nonzero((~pred) & y))
            denom = 1.25 * tp + 0.25 * fn + fp
            f05 = (1.25 * tp / denom) if denom else 0.0
            if f05 > best_f05:
                best_f05 = f05
                best_thr = float(t)
        thresholds[l_idx] = best_thr
    return thresholds


def weighted_sim_matrix(
    weights: Tuple[float, float, float],
    s_sim: np.ndarray,
    u_sim: np.ndarray,
    b_sim: np.ndarray,
) -> np.ndarray:
    ws, wu, wb = weights
    return (ws * s_sim) + (wu * u_sim) + (wb * b_sim)


def select_diverse_anchors(
    pos_indices: np.ndarray,
    k: int,
    prompt_scores_all: np.ndarray,
    pair_sim: np.ndarray,
) -> np.ndarray:
    """Deterministic maximin diversity anchor selection from tuning positives.

    1. Start with the positive closest to the label prompt vector.
    2. Greedily add the remaining positive with the lowest max similarity
       to the already-chosen anchors.
    """
    if pos_indices.size <= k:
        return pos_indices.copy()

    # Seed with the positive having highest similarity to the label prompt
    seed_pos = int(pos_indices[int(np.argmax(prompt_scores_all[pos_indices]))])
    chosen: List[int] = [seed_pos]
    remaining: List[int] = [int(i) for i in pos_indices if int(i) != seed_pos]

    while len(chosen) < k and remaining:
        # For each remaining positive, compute max similarity to chosen set
        max_to_chosen = pair_sim[np.ix_(remaining, chosen)].max(axis=1)
        next_local = int(np.argmin(max_to_chosen))
        chosen.append(remaining.pop(next_local))

    return np.array(chosen, dtype=int)


def format_weights(w: Tuple[float, float, float]) -> str:
    return f"snd={w[0]:.1f} subj={w[1]:.2f} snip={w[2]:.2f}"


def per_label_f1s(preds: np.ndarray, truth: np.ndarray) -> List[float]:
    return [
        micro_metrics(preds[i : i + 1], truth[i : i + 1])["f1"]
        for i in range(preds.shape[0])
    ]


def run_experiment_b(
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    truth: np.ndarray,
    tune_idx: np.ndarray,
    hold_idx: np.ndarray,
) -> Tuple[Tuple[float, float, float], List[dict]]:
    """Evaluate field-weight grid for prompt-only scoring (no anchors/promo/state/neg)."""
    splits: List[Tuple[float, float, float]] = []
    for ws in SENDER_WEIGHT_GRID:
        for wu in SUBJECT_WEIGHT_GRID:
            wb = round(1.0 - ws - wu, 10)
            if wb >= 0.0:
                splits.append((ws, wu, wb))

    records: List[dict] = []
    per_label_best: List[Tuple[float, Tuple[float, float, float], float]] = [
        (-1.0, PLAIN_SPLIT, 0.0) for _ in LABELS
    ]

    for w in splits:
        full_scores = weighted_sim_matrix(w, cat_sender_sims, cat_subj_sims, cat_snip_sims)
        tune_scores = full_scores[:, tune_idx]
        hold_scores = full_scores[:, hold_idx]
        tune_truth = truth[:, tune_idx]
        hold_truth = truth[:, hold_idx]

        thrs = tune_thresholds_f05(tune_scores, tune_truth)
        tune_preds = tune_scores >= thrs[:, None]
        hold_preds = hold_scores >= thrs[:, None]
        tm = micro_metrics(tune_preds, tune_truth)
        hm = micro_metrics(hold_preds, hold_truth)

        for l_idx in range(len(LABELS)):
            lm_t = micro_metrics(tune_preds[l_idx : l_idx + 1], tune_truth[l_idx : l_idx + 1])
            lm_h = micro_metrics(hold_preds[l_idx : l_idx + 1], hold_truth[l_idx : l_idx + 1])
            if lm_t["f05"] > per_label_best[l_idx][0]:
                per_label_best[l_idx] = (lm_t["f05"], w, lm_h["f05"])

        records.append(
            {
                "weights": w,
                "tune": tm,
                "hold": hm,
                "thrs": thrs,
            }
        )

    # Pick Experiment B's winning split strictly on TUNING micro F0.5 to avoid holdout leakage
    best_by_tune = max(records, key=lambda r: r["tune"]["f05"])

    # Also compute the current-equivalent split (0.0, 0.54, 0.46)
    plain_scores = weighted_sim_matrix(PLAIN_SPLIT, cat_sender_sims, cat_subj_sims, cat_snip_sims)
    plain_thrs = tune_thresholds_f05(plain_scores[:, tune_idx], truth[:, tune_idx])
    plain_tm = micro_metrics(plain_scores[:, tune_idx] >= plain_thrs[:, None], truth[:, tune_idx])
    plain_hm = micro_metrics(plain_scores[:, hold_idx] >= plain_thrs[:, None], truth[:, hold_idx])

    return best_by_tune["weights"], records, (plain_tm, plain_hm), per_label_best


def print_experiment_b(
    best_w: Tuple[float, float, float],
    records: List[dict],
    plain_metrics: Tuple[dict, dict],
    per_label_best: List[Tuple[float, Tuple[float, float, float], float]],
) -> None:
    print("\n" + "=" * 98)
    print("EXPERIMENT B: FIELD WEIGHT SPLITS  (prompt-only raw weighted sim, per-label F0.5 thr on tune)")
    print("=" * 98)
    print(f"Selected split for Exp A/C (best TUNING micro F0.5): {format_weights(best_w)}")

    ranked = sorted(records, key=lambda r: r["hold"]["f05"], reverse=True)
    print(f"\nTop 10 splits by HOLDOUT micro F0.5 (out of {len(records)} valid splits):")
    print(
        f"{'#':>2s} {'weights':24s} | {'tuneF0.5':>8s} | {'holdF0.5':>8s} {'holdF1':>7s} "
        f"{'holdP':>6s} {'holdR':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s}"
    )
    print("-" * 89)
    for rank, r in enumerate(ranked[:10], start=1):
        tm, hm = r["tune"], r["hold"]
        print(
            f"{rank:2d} {format_weights(r['weights']):24s} | {tm['f05']:8.4f} | "
            f"{hm['f05']:8.4f} {hm['f1']:7.3f} {hm['p']:6.3f} {hm['r']:6.3f} "
            f"{hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d}"
        )

    ptm, phm = plain_metrics
    print(
        f"\nCurrent-equiv ({format_weights(PLAIN_SPLIT)}): "
        f"tuneF0.5 {ptm['f05']:.4f} | holdF0.5 {phm['f05']:.4f} holdF1 {phm['f1']:.3f} "
        f"holdP {phm['p']:.3f} holdR {phm['r']:.3f} "
        f"(TP {phm['tp']} FP {phm['fp']} FN {phm['fn']})"
    )

    print("\nBest split per label (selected on TUNING F0.5):")
    for i, label in enumerate(LABELS):
        t_f05, w, h_f05 = per_label_best[i]
        print(
            f"  {label:26s} {format_weights(w):24s}  tuneF0.5 {t_f05:.4f}  holdF0.5 {h_f05:.4f}"
        )


def compute_anchor_scores(
    weights: Tuple[float, float, float],
    k: int,
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    truth: np.ndarray,
    tune_idx: np.ndarray,
    hold_idx: np.ndarray,
) -> Tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """Build k diverse anchors per label from tuning positives only.

    Returns:
      tune_max_scores, hold_max_scores, tune_cent_scores, hold_cent_scores,
      valid_tune_mask (bool (L, len(tune_idx)), False for chosen anchor positions).
    """
    n_labels = len(LABELS)
    n_tune = tune_idx.size
    n_hold = hold_idx.size

    pair_sender = sender_vecs @ sender_vecs.T
    pair_subj = subj_vecs @ subj_vecs.T
    pair_snip = snippet_vecs @ snippet_vecs.T
    pair_sim = weighted_sim_matrix(weights, pair_sender, pair_subj, pair_snip)
    prompt_scores_all = weighted_sim_matrix(weights, cat_sender_sims, cat_subj_sims, cat_snip_sims)

    tune_pos_map = {int(g): pos for pos, g in enumerate(tune_idx)}
    tune_max = np.zeros((n_labels, n_tune), dtype=np.float64)
    hold_max = np.zeros((n_labels, n_hold), dtype=np.float64)
    tune_cent = np.zeros((n_labels, n_tune), dtype=np.float64)
    hold_cent = np.zeros((n_labels, n_hold), dtype=np.float64)
    valid_tune_mask = np.ones((n_labels, n_tune), dtype=bool)

    ws, wu, wb = weights
    for l_idx in range(n_labels):
        tune_pos_global = tune_idx[truth[l_idx, tune_idx]]
        anchors_global = select_diverse_anchors(
            tune_pos_global,
            k,
            prompt_scores_all[l_idx],
            pair_sim,
        )
        # Exclude chosen anchors when selecting per-label threshold on tuning set
        for g in anchors_global:
            valid_tune_mask[l_idx, tune_pos_map[int(g)]] = False

        # Max-over-anchors similarity
        tune_max[l_idx] = pair_sim[np.ix_(anchors_global, tune_idx)].max(axis=0)
        hold_max[l_idx] = pair_sim[np.ix_(anchors_global, hold_idx)].max(axis=0)

        # Centroid similarity (L2-normalized mean anchor vector per field)
        c_sender = l2_normalize_vec(sender_vecs[anchors_global].mean(axis=0))
        c_subj = l2_normalize_vec(subj_vecs[anchors_global].mean(axis=0))
        c_snip = l2_normalize_vec(snippet_vecs[anchors_global].mean(axis=0))

        tune_cent[l_idx] = (
            ws * (sender_vecs[tune_idx] @ c_sender)
            + wu * (subj_vecs[tune_idx] @ c_subj)
            + wb * (snippet_vecs[tune_idx] @ c_snip)
        )
        hold_cent[l_idx] = (
            ws * (sender_vecs[hold_idx] @ c_sender)
            + wu * (subj_vecs[hold_idx] @ c_subj)
            + wb * (snippet_vecs[hold_idx] @ c_snip)
        )

    return tune_max, hold_max, tune_cent, hold_cent, valid_tune_mask


def run_and_print_experiment_a(
    best_w: Tuple[float, float, float],
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    raw_prompt_scores: np.ndarray,
    truth: np.ndarray,
    tune_idx: np.ndarray,
    hold_idx: np.ndarray,
    curr_hold_preds: np.ndarray,
    best_hold_preds: np.ndarray,
) -> None:
    print("\n" + "=" * 98)
    print("EXPERIMENT A: EXAMPLE ANCHORS  (diverse maximin from tuning set; evaluated on holdout)")
    print("=" * 98)

    hold_truth = truth[:, hold_idx]
    tune_truth = truth[:, tune_idx]
    raw_tune = raw_prompt_scores[:, tune_idx]
    raw_hold = raw_prompt_scores[:, hold_idx]

    # Baselines on same holdout
    for b_name, b_preds in [
        ("BASELINE current_config", curr_hold_preds),
        ("BASELINE sweep_best_config", best_hold_preds),
    ]:
        bm = micro_metrics(b_preds, hold_truth)
        print(
            f"{b_name:28s}  HOLD: P {bm['p']:.3f} R {bm['r']:.3f} "
            f"F1 {bm['f1']:.3f} F0.5 {bm['f05']:.4f} "
            f"(TP {bm['tp']:3d} FP {bm['fp']:3d} FN {bm['fn']:3d})"
        )

    short_labels = ["japp", "schl", "appt", "socm", "verc", "prom", "jalt"]
    weight_sets = [
        ("Exp B best split", best_w),
        ("Plain subj+snip", PLAIN_SPLIT),
    ]

    for w_name, weights in weight_sets:
        print(f"\n--- {w_name} ({format_weights(weights)}) ---")
        print(
            f"{'k':>2s} {'method':11s} | {'P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s} "
            f"{'TP':>3s} {'FP':>3s} {'FN':>3s} | "
            + " ".join(f"{sl:>5s}" for sl in short_labels)
        )
        print("-" * 102)
        for k in K_VALUES:
            t_max, h_max, t_cent, h_cent, valid_mask = compute_anchor_scores(
                weights,
                k,
                sender_vecs,
                subj_vecs,
                snippet_vecs,
                cat_sender_sims,
                cat_subj_sims,
                cat_snip_sims,
                truth,
                tune_idx,
                hold_idx,
            )
            methods = [
                ("max", t_max, h_max),
                ("centroid", t_cent, h_cent),
                ("prompt+max", 0.5 * raw_tune + 0.5 * t_max, 0.5 * raw_hold + 0.5 * h_max),
            ]
            for m_name, t_scores, h_scores in methods:
                thrs = tune_thresholds_f05(t_scores, tune_truth, valid_mask=valid_mask)
                h_preds = h_scores >= thrs[:, None]
                hm = micro_metrics(h_preds, hold_truth)
                f1s = per_label_f1s(h_preds, hold_truth)
                f1_str = " ".join(f"{v:5.2f}" for v in f1s)
                print(
                    f"{k:2d} {m_name:11s} | {hm['p']:6.3f} {hm['r']:6.3f} {hm['f1']:6.3f} {hm['f05']:6.4f} "
                    f"{hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d} | {f1_str}"
                )


def run_and_print_experiment_c(
    emails: List[dict],
    best_w: Tuple[float, float, float],
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    truth: np.ndarray,
    tune_idx: np.ndarray,
    hold_idx: np.ndarray,
) -> None:
    print("\n" + "=" * 98)
    print(f"EXPERIMENT C: SENDER MEMORY  (Exp A max k=5 and k=10, {format_weights(best_w)}, exact sender match)")
    print("  Note: tuning uses leave-one-out sender match (no self-match); holdout matches all tune positives.")
    print("=" * 98)

    senders = [(e.get("sender") or "").strip() for e in emails]
    n_labels = len(LABELS)
    n_tune = tune_idx.size
    n_hold = hold_idx.size

    # Build sender-match matrices without self-leakage on tuning
    tune_sender_match = np.zeros((n_labels, n_tune), dtype=np.float64)
    hold_sender_match = np.zeros((n_labels, n_hold), dtype=np.float64)

    for l_idx in range(n_labels):
        # Count occurrences of each sender among tuning positives for this label
        sender_counts: Dict[str, int] = {}
        for g in tune_idx:
            if truth[l_idx, g] and senders[g]:
                sender_counts[senders[g]] = sender_counts.get(senders[g], 0) + 1

        # Leave-one-out on tuning set
        for t_pos, g in enumerate(tune_idx):
            snd = senders[g]
            if not snd:
                continue
            count = sender_counts.get(snd, 0)
            other_count = count - (1 if truth[l_idx, g] else 0)
            if other_count > 0:
                tune_sender_match[l_idx, t_pos] = 1.0

        # Holdout matches against all tuning positive senders
        known_senders: Set[str] = set(sender_counts.keys())
        for h_pos, g in enumerate(hold_idx):
            if senders[g] and senders[g] in known_senders:
                hold_sender_match[l_idx, h_pos] = 1.0

    tune_truth = truth[:, tune_idx]
    hold_truth = truth[:, hold_idx]
    total_hold_pairs = int(hold_truth.size)

    for k in (5, 10):
        t_max, h_max, _, _, valid_mask = compute_anchor_scores(
            best_w,
            k,
            sender_vecs,
            subj_vecs,
            snippet_vecs,
            cat_sender_sims,
            cat_subj_sims,
            cat_snip_sims,
            truth,
            tune_idx,
            hold_idx,
        )

        print(f"\n--- k = {k} ---")
        print(
            f"{'bonus':>6s} | {'P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s}"
            f" {'TP':>3s} {'FP':>3s} {'FN':>3s} {'TN':>3s}"
        )
        print("-" * 54)
        for bonus in SENDER_BONUSES:
            t_scores = t_max + bonus * tune_sender_match
            h_scores = h_max + bonus * hold_sender_match
            thrs = tune_thresholds_f05(t_scores, tune_truth, valid_mask=valid_mask)
            h_preds = h_scores >= thrs[:, None]
            hm = micro_metrics(h_preds, hold_truth)
            tn = total_hold_pairs - hm["tp"] - hm["fp"] - hm["fn"]
            print(
                f"{bonus:6.2f} | {hm['p']:6.3f} {hm['r']:6.3f} {hm['f1']:6.3f} {hm['f05']:6.4f} "
                f"{hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d} {tn:3d}"
            )


def sender_disjoint_split(
    emails: List[dict],
    truth: np.ndarray,
    hold_target: int,
    seed: int,
) -> Tuple[np.ndarray, np.ndarray]:
    """Deterministic sender-disjoint split (no sender appears in both splits).

    Groups emails by stripped sender string, shuffles sender groups with `seed`,
    and greedily assigns whole sender groups to holdout until reaching ~hold_target
    emails while trying to keep every label represented in both splits.
    """
    groups: Dict[str, List[int]] = {}
    for idx, e in enumerate(emails):
        snd = (e.get("sender") or "").strip()
        groups.setdefault(snd, []).append(idx)

    sender_keys = sorted(groups.keys())
    rng = np.random.default_rng(seed)
    rng.shuffle(sender_keys)

    total_pos = truth.sum(axis=1)
    hold_pos = np.zeros(truth.shape[0], dtype=int)
    hold_set: Set[str] = set()
    hold_count = 0

    def can_move_to_hold(key: str) -> bool:
        idxs = groups[key]
        grp_pos = truth[:, idxs].sum(axis=1)
        # Never leave any label with 0 positives in tuning
        remaining = total_pos - (hold_pos + grp_pos)
        return bool(np.all(remaining >= 1))

    # First pass: prioritize covering any label that currently has 0 positives in holdout
    for key in sender_keys:
        if np.all(hold_pos >= 1):
            break
        idxs = groups[key]
        grp_pos = truth[:, idxs].sum(axis=1)
        covers_missing = bool(np.any((hold_pos == 0) & (grp_pos > 0)))
        if covers_missing and can_move_to_hold(key):
            hold_set.add(key)
            hold_pos += grp_pos
            hold_count += len(idxs)

    # Second pass: greedily add whole sender groups until reaching ~hold_target
    for key in sender_keys:
        if key in hold_set:
            continue
        if hold_count >= hold_target:
            break
        idxs = groups[key]
        if not can_move_to_hold(key):
            continue
        # Stop if adding this group moves us further from hold_target than stopping now
        if abs((hold_count + len(idxs)) - hold_target) > abs(hold_count - hold_target):
            continue
        grp_pos = truth[:, idxs].sum(axis=1)
        hold_set.add(key)
        hold_pos += grp_pos
        hold_count += len(idxs)

    tune_idx = np.sort(
        np.array(
            [i for k in sender_keys if k not in hold_set for i in groups[k]],
            dtype=int,
        )
    )
    hold_idx = np.sort(
        np.array(
            [i for k in sender_keys if k in hold_set for i in groups[k]],
            dtype=int,
        )
    )
    return tune_idx, hold_idx


def run_and_print_experiment_d(
    emails: List[dict],
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    truth: np.ndarray,
) -> None:
    exp_d_weights = (0.5, 0.0, 0.5)  # sender 0.5 / subject 0.0 / snippet 0.5
    hold_target = len(emails) - TUNE_SIZE

    d_tune_idx, d_hold_idx = sender_disjoint_split(emails, truth, hold_target, SEED)
    senders = [(e.get("sender") or "").strip() for e in emails]
    tune_senders: Set[str] = {senders[int(i)] for i in d_tune_idx}
    hold_senders: Set[str] = {senders[int(i)] for i in d_hold_idx}
    overlap = tune_senders & hold_senders

    print("\n" + "=" * 98)
    print(
        f"EXPERIMENT D: SENDER-DISJOINT HOLDOUT  "
        f"(seed={SEED}, weights {format_weights(exp_d_weights)}, max-over-anchors)"
    )
    print("=" * 98)
    print(
        f"Split: {len(d_tune_idx)} tune ({len(tune_senders)} unique senders) / "
        f"{len(d_hold_idx)} holdout ({len(hold_senders)} unique senders)"
    )
    print(f"Sender overlap count: {len(overlap)} (assert zero)")
    assert len(overlap) == 0, f"Expected zero sender overlap, found {len(overlap)}"

    print("\nPer-label positive counts (tune / holdout):")
    for i, label in enumerate(LABELS):
        t_pos = int(truth[i, d_tune_idx].sum())
        h_pos = int(truth[i, d_hold_idx].sum())
        print(f"  {label:26s}  tune {t_pos:3d}  hold {h_pos:3d}")

    d_tune_truth = truth[:, d_tune_idx]
    d_hold_truth = truth[:, d_hold_idx]
    total_hold_pairs = int(d_hold_truth.size)

    # Same-split prompt-only baseline (few-word prompts, raw sender/snippet weighted sim)
    prompt_scores = weighted_sim_matrix(
        exp_d_weights, cat_sender_sims, cat_subj_sims, cat_snip_sims
    )
    prompt_thrs = tune_thresholds_f05(prompt_scores[:, d_tune_idx], d_tune_truth)
    prompt_hold_preds = prompt_scores[:, d_hold_idx] >= prompt_thrs[:, None]
    pm = micro_metrics(prompt_hold_preds, d_hold_truth)
    p_tn = total_hold_pairs - pm["tp"] - pm["fp"] - pm["fn"]
    print(
        f"\nBASELINE prompt-only ({format_weights(exp_d_weights)}): "
        f"HOLD P {pm['p']:.3f} R {pm['r']:.3f} F1 {pm['f1']:.3f} F0.5 {pm['f05']:.4f} "
        f"(TP {pm['tp']:3d} FP {pm['fp']:3d} FN {pm['fn']:3d} TN {p_tn:3d})"
    )

    # Pairwise weighted similarity across all emails for anchor selection & LOO scoring
    n_labels = len(LABELS)
    pair_sim = weighted_sim_matrix(
        exp_d_weights,
        sender_vecs @ sender_vecs.T,
        subj_vecs @ subj_vecs.T,
        snippet_vecs @ snippet_vecs.T,
    )
    tune_pos_map = {int(g): pos for pos, g in enumerate(d_tune_idx)}

    k_b0_preds: Dict[int, np.ndarray] = {}
    k_b0_thrs: Dict[int, np.ndarray] = {}
    k_anchor_counts: Dict[int, List[int]] = {}
    k_chosen: Dict[int, List[np.ndarray]] = {}
    k10_hold_scores = None

    print(
        "\nThreshold method: LOO anchor scores (each anchor scored max-over-other-anchors; "
        "non-anchor tune positives & all tune negatives scored max-over-all-anchors), "
        "maximizing F0.5."
    )
    print(f"\n{'k':>2s} | {'P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s} {'TN':>3s}")
    print("-" * 50)

    for k in (5, 10):
        h_scores = np.zeros((n_labels, d_hold_idx.size), dtype=np.float64)
        thrs = np.zeros(n_labels, dtype=np.float64)
        counts: List[int] = []
        chosen_list: List[np.ndarray] = []

        for l_idx in range(n_labels):
            tune_pos_global = d_tune_idx[truth[l_idx, d_tune_idx]]
            actual_k = min(k, len(tune_pos_global))
            chosen = select_diverse_anchors(
                tune_pos_global,
                actual_k,
                prompt_scores[l_idx],
                pair_sim,
            )
            counts.append(len(chosen))
            chosen_list.append(chosen)

            # Build tuning score vector:
            #   - All tuning emails initially scored max-over-all-chosen-anchors
            #   - Each chosen anchor replaced with max-over-OTHER-chosen-anchors (LOO)
            t_scores = pair_sim[np.ix_(chosen, d_tune_idx)].max(axis=0).astype(np.float64)
            for pos_a, g_a in enumerate(chosen):
                t_pos = tune_pos_map[int(g_a)]
                if len(chosen) > 1:
                    others = np.delete(chosen, pos_a)
                    t_scores[t_pos] = float(pair_sim[others, int(g_a)].max())
                else:
                    t_scores[t_pos] = 0.0

            # Holdout scored max-over-all-chosen-anchors
            h_scores[l_idx] = pair_sim[np.ix_(chosen, d_hold_idx)].max(axis=0)

            # Choose threshold maximizing F0.5 on the LOO tuning sample
            y_tune = d_tune_truth[l_idx]
            best_f05 = -1.0
            best_thr = 0.5
            for t in THR_GRID:
                pred = t_scores >= t
                tp = int(np.count_nonzero(pred & y_tune))
                fp = int(np.count_nonzero(pred & (~y_tune)))
                fn = int(np.count_nonzero((~pred) & y_tune))
                denom = 1.25 * tp + 0.25 * fn + fp
                f05 = (1.25 * tp / denom) if denom else 0.0
                if f05 > best_f05:
                    best_f05 = f05
                    best_thr = float(t)
            thrs[l_idx] = best_thr

        h_preds = h_scores >= thrs[:, None]
        hm = micro_metrics(h_preds, d_hold_truth)
        tn = total_hold_pairs - hm["tp"] - hm["fp"] - hm["fn"]
        print(
            f"{k:2d} | {hm['p']:6.3f} {hm['r']:6.3f} {hm['f1']:6.3f} {hm['f05']:6.4f} "
            f"{hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d} {tn:3d}"
        )

        k_b0_preds[k] = h_preds
        k_b0_thrs[k] = thrs
        k_anchor_counts[k] = counts
        k_chosen[k] = chosen_list
        if k == 10:
            k10_hold_scores = h_scores

    # Per-label anchor counts and LOO thresholds side by side for k=5 and k=10
    print("\nPer-label actual anchor counts and LOO tuning thresholds (bonus=0.00):")
    print(f"{'label':28s} {'avail':>5s} {'k=5 n':>6s} {'k=10 n':>6s} | {'k=5 thr':>8s} {'k=10 thr':>9s} {'diff':>7s}")
    print("-" * 78)
    for i, label in enumerate(LABELS):
        avail = int(truth[i, d_tune_idx].sum())
        t5 = float(k_b0_thrs[5][i])
        t10 = float(k_b0_thrs[10][i])
        print(
            f"{label:28s} {avail:5d} {k_anchor_counts[5][i]:6d} {k_anchor_counts[10][i]:6d} | "
            f"{t5:8.3f} {t10:9.3f} {t10 - t5:+7.3f}"
        )

    for k in (5, 10):
        print(f"\nPer-label holdout metrics at k={k}, bonus=0.00 (sender-disjoint holdout):")
        print(f"{'label':28s} {'P':>6s} {'R':>6s} {'F1':>6s} {'TP':>4s} {'FP':>4s} {'FN':>4s}")
        print("-" * 63)
        for i, label in enumerate(LABELS):
            m = micro_metrics(k_b0_preds[k][i : i + 1], d_hold_truth[i : i + 1])
            print(
                f"{label:28s} {m['p']:6.3f} {m['r']:6.3f} {m['f1']:6.3f}"
                f" {m['tp']:4d} {m['fp']:4d} {m['fn']:4d}"
            )

    # Appointments anchor inspection (k=5 and k=10) and top 5 FPs at k=10, bonus=0.00
    appt_idx = LABELS.index("appointments")
    appt_avail = int(truth[appt_idx, d_tune_idx].sum())

    for k in (5, 10):
        chosen = k_chosen[k][appt_idx]
        print(f"\nAppointments anchors chosen at k={k} ({len(chosen)} of {appt_avail} tune positives):")
        for rank, g_idx in enumerate(chosen, start=1):
            e = emails[int(g_idx)]
            snd = " ".join((e.get("sender") or "").split())[:42]
            subj = " ".join((e.get("subject") or "").split())[:80]
            print(f"  {rank:2d}. {snd:42s} | {subj}")

    appt_fps: List[Tuple[float, str, str]] = []
    for h_pos, g_idx in enumerate(d_hold_idx):
        if (not bool(d_hold_truth[appt_idx, h_pos])) and bool(k_b0_preds[10][appt_idx, h_pos]):
            e = emails[int(g_idx)]
            snd = " ".join((e.get("sender") or "").split())[:42]
            subj = " ".join((e.get("subject") or "").split())[:80]
            appt_fps.append((float(k10_hold_scores[appt_idx, h_pos]), snd, subj))
    appt_fps.sort(key=lambda x: x[0], reverse=True)

    print(
        f"\nTop 5 appointments FALSE POSITIVES at k=10, bonus=0.00 "
        f"(total FPs: {len(appt_fps)}, thr={k_b0_thrs[10][appt_idx]:.3f}):"
    )
    if not appt_fps:
        print("  (none)")
    for rank, (score, snd, subj) in enumerate(appt_fps[:5], start=1):
        print(f"  {rank}. {score:+.4f} | {snd:42s} | {subj}")


def run_and_print_experiment_e(
    emails: List[dict],
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    truth: np.ndarray,
    strat_tune_idx: np.ndarray,
    strat_hold_idx: np.ndarray,
) -> None:
    exp_e_weights = (0.5, 0.0, 0.5)  # sender 0.5 / subject 0.0 / snippet 0.5
    hold_target = len(emails) - TUNE_SIZE
    sd_tune_idx, sd_hold_idx = sender_disjoint_split(emails, truth, hold_target, SEED)

    print("\n" + "=" * 98)
    print(
        f"EXPERIMENT E: ONE GLOBAL THRESHOLD  "
        f"(weights {format_weights(exp_e_weights)}, max-over-anchors, pooled LOO micro F0.5)"
    )
    print("=" * 98)

    senders = [(e.get("sender") or "").strip() for e in emails]
    n_labels = len(LABELS)
    pair_sim = weighted_sim_matrix(
        exp_e_weights,
        sender_vecs @ sender_vecs.T,
        subj_vecs @ subj_vecs.T,
        snippet_vecs @ snippet_vecs.T,
    )
    prompt_scores = weighted_sim_matrix(
        exp_e_weights, cat_sender_sims, cat_subj_sims, cat_snip_sims
    )

    splits = [
        ("Stratified 175/75 (seed=42)", strat_tune_idx, strat_hold_idx),
        ("Sender-disjoint (from D)", sd_tune_idx, sd_hold_idx),
    ]

    for split_name, t_idx, h_idx in splits:
        print(f"\n=== SPLIT: {split_name} ({len(t_idx)} tune / {len(h_idx)} holdout) ===")
        t_truth = truth[:, t_idx]
        h_truth = truth[:, h_idx]
        total_hold_pairs = int(h_truth.size)
        tune_pos_map = {int(g): pos for pos, g in enumerate(t_idx)}

        # Leave-one-out sender match on tuning; all tuning positive senders on holdout
        tune_sender_match = np.zeros((n_labels, t_idx.size), dtype=np.float64)
        hold_sender_match = np.zeros((n_labels, h_idx.size), dtype=np.float64)
        for l_idx in range(n_labels):
            sender_counts: Dict[str, int] = {}
            for g in t_idx:
                if truth[l_idx, g] and senders[g]:
                    sender_counts[senders[g]] = sender_counts.get(senders[g], 0) + 1
            for t_pos, g in enumerate(t_idx):
                snd = senders[g]
                if not snd:
                    continue
                other_count = sender_counts.get(snd, 0) - (1 if truth[l_idx, g] else 0)
                if other_count > 0:
                    tune_sender_match[l_idx, t_pos] = 1.0
            known_senders: Set[str] = set(sender_counts.keys())
            for h_pos, g in enumerate(h_idx):
                if senders[g] and senders[g] in known_senders:
                    hold_sender_match[l_idx, h_pos] = 1.0

        print(
            f"{'k':>2s} {'bonus':>6s} {'g_thr':>6s} | {'P':>6s} {'R':>6s} "
            f"{'F1':>6s} {'F0.5':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s} {'TN':>3s}"
        )
        print("-" * 65)

        k10_b0_h_scores = None
        k10_b0_thr = None

        for k in (5, 10):
            # Build LOO tuning scores and holdout scores (base anchor similarity, bonus=0)
            t_base = np.zeros((n_labels, t_idx.size), dtype=np.float64)
            h_base = np.zeros((n_labels, h_idx.size), dtype=np.float64)

            for l_idx in range(n_labels):
                tune_pos_global = t_idx[truth[l_idx, t_idx]]
                actual_k = min(k, len(tune_pos_global))
                chosen = select_diverse_anchors(
                    tune_pos_global,
                    actual_k,
                    prompt_scores[l_idx],
                    pair_sim,
                )

                t_row = pair_sim[np.ix_(chosen, t_idx)].max(axis=0).astype(np.float64)
                for pos_a, g_a in enumerate(chosen):
                    t_pos = tune_pos_map[int(g_a)]
                    if len(chosen) > 1:
                        others = np.delete(chosen, pos_a)
                        t_row[t_pos] = float(pair_sim[others, int(g_a)].max())
                    else:
                        t_row[t_pos] = 0.0
                t_base[l_idx] = t_row
                h_base[l_idx] = pair_sim[np.ix_(chosen, h_idx)].max(axis=0)

            for bonus in (0.0, 0.10):
                t_scores = t_base + bonus * tune_sender_match
                h_scores = h_base + bonus * hold_sender_match

                # Single global threshold maximizing pooled micro F0.5 on LOO tuning sample
                best_f05 = -1.0
                best_thr = 0.5
                for t in THR_GRID:
                    preds = t_scores >= t
                    tp = int(np.count_nonzero(preds & t_truth))
                    fp = int(np.count_nonzero(preds & (~t_truth)))
                    fn = int(np.count_nonzero((~preds) & t_truth))
                    denom = 1.25 * tp + 0.25 * fn + fp
                    f05 = (1.25 * tp / denom) if denom else 0.0
                    if f05 > best_f05:
                        best_f05 = f05
                        best_thr = float(t)

                h_preds = h_scores >= best_thr
                hm = micro_metrics(h_preds, h_truth)
                tn = total_hold_pairs - hm["tp"] - hm["fp"] - hm["fn"]
                print(
                    f"{k:2d} {bonus:6.2f} {best_thr:6.3f} | {hm['p']:6.3f} {hm['r']:6.3f} "
                    f"{hm['f1']:6.3f} {hm['f05']:6.4f} {hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d} {tn:3d}"
                )

                if k == 10 and bonus == 0.0:
                    k10_b0_h_scores = h_scores
                    k10_b0_thr = best_thr

        # Per-label holdout metrics at k=10, bonus=0.00
        k10_preds = k10_b0_h_scores >= k10_b0_thr
        print(f"\nPer-label holdout metrics at k=10, bonus=0.00 (global thr={k10_b0_thr:.3f}):")
        print(f"{'label':28s} {'P':>6s} {'R':>6s} {'F1':>6s} {'TP':>4s} {'FP':>4s} {'FN':>4s}")
        print("-" * 63)
        for i, label in enumerate(LABELS):
            m = micro_metrics(k10_preds[i : i + 1], h_truth[i : i + 1])
            print(
                f"{label:28s} {m['p']:6.3f} {m['r']:6.3f} {m['f1']:6.3f}"
                f" {m['tp']:4d} {m['fp']:4d} {m['fn']:4d}"
            )

        # Global threshold sensitivity (+/- 0.05) at k=10, bonus=0.00
        print(f"\nThreshold sensitivity around global thr={k10_b0_thr:.3f} (k=10, bonus=0.00):")
        print(f"{'delta':>7s} {'thr':>6s} | {'P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s} {'TN':>3s}")
        print("-" * 65)
        for delta in (-0.05, 0.0, 0.05):
            thr = k10_b0_thr + delta
            sm = micro_metrics(k10_b0_h_scores >= thr, h_truth)
            s_tn = total_hold_pairs - sm["tp"] - sm["fp"] - sm["fn"]
            print(
                f"{delta:+7.2f} {thr:6.3f} | {sm['p']:6.3f} {sm['r']:6.3f} "
                f"{sm['f1']:6.3f} {sm['f05']:6.4f} {sm['tp']:3d} {sm['fp']:3d} {sm['fn']:3d} {s_tn:3d}"
            )


def run_and_print_experiment_f(
    emails: List[dict],
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    truth: np.ndarray,
    strat_tune_idx: np.ndarray,
    strat_hold_idx: np.ndarray,
) -> None:
    exp_f_weights = (0.5, 0.0, 0.5)  # sender 0.5 / subject 0.0 / snippet 0.5
    hold_target = len(emails) - TUNE_SIZE
    sd_tune_idx, sd_hold_idx = sender_disjoint_split(emails, truth, hold_target, SEED)
    eps = 1e-6

    print("\n" + "=" * 98)
    print(
        f"EXPERIMENT F: SCORE NORMALIZATION + ONE GLOBAL THRESHOLD  "
        f"(no bonus, weights {format_weights(exp_f_weights)}, pooled LOO micro F0.5)"
    )
    print("=" * 98)

    n_labels = len(LABELS)
    pair_sim = weighted_sim_matrix(
        exp_f_weights,
        sender_vecs @ sender_vecs.T,
        subj_vecs @ subj_vecs.T,
        snippet_vecs @ snippet_vecs.T,
    )
    prompt_scores = weighted_sim_matrix(
        exp_f_weights, cat_sender_sims, cat_subj_sims, cat_snip_sims
    )

    splits = [
        ("Stratified 175/75 (seed=42)", strat_tune_idx, strat_hold_idx),
        ("Sender-disjoint (from D)", sd_tune_idx, sd_hold_idx),
    ]
    schemes = ["raw", "ratio_mean", "ratio_median", "z_neg", "gap"]

    def best_global_thr(t_scores: np.ndarray, t_truth: np.ndarray, is_raw: bool) -> float:
        grid = THR_GRID if is_raw else np.linspace(float(t_scores.min()), float(t_scores.max()), 401)
        best_f05 = -1.0
        best_thr = float(grid[0])
        for thr in grid:
            preds = t_scores >= thr
            tp = int(np.count_nonzero(preds & t_truth))
            fp = int(np.count_nonzero(preds & (~t_truth)))
            fn = int(np.count_nonzero((~preds) & t_truth))
            denom = 1.25 * tp + 0.25 * fn + fp
            f05 = (1.25 * tp / denom) if denom else 0.0
            if f05 > best_f05:
                best_f05 = f05
                best_thr = float(thr)
        return best_thr

    best_sd_k10 = None  # (f05, scheme, thr, preds, h_truth)

    for split_name, t_idx, h_idx in splits:
        print(f"\n=== SPLIT: {split_name} ({len(t_idx)} tune / {len(h_idx)} holdout) ===")
        t_truth = truth[:, t_idx]
        h_truth = truth[:, h_idx]
        total_hold_pairs = int(h_truth.size)
        tune_pos_map = {int(g): pos for pos, g in enumerate(t_idx)}

        for k in (5, 10):
            # Build raw LOO tuning scores, holdout scores, and per-label anchor LOO + neg samples
            t_raw = np.zeros((n_labels, t_idx.size), dtype=np.float64)
            h_raw = np.zeros((n_labels, h_idx.size), dtype=np.float64)
            anchor_loo_vals: List[np.ndarray] = []
            tune_neg_vals: List[np.ndarray] = []

            for l_idx in range(n_labels):
                tune_pos_global = t_idx[truth[l_idx, t_idx]]
                actual_k = min(k, len(tune_pos_global))
                chosen = select_diverse_anchors(
                    tune_pos_global,
                    actual_k,
                    prompt_scores[l_idx],
                    pair_sim,
                )

                t_row = pair_sim[np.ix_(chosen, t_idx)].max(axis=0).astype(np.float64)
                loo_vals = np.zeros(len(chosen), dtype=np.float64)
                for pos_a, g_a in enumerate(chosen):
                    t_pos = tune_pos_map[int(g_a)]
                    if len(chosen) > 1:
                        others = np.delete(chosen, pos_a)
                        val = float(pair_sim[others, int(g_a)].max())
                    else:
                        val = 0.0
                    t_row[t_pos] = val
                    loo_vals[pos_a] = val

                t_raw[l_idx] = t_row
                h_raw[l_idx] = pair_sim[np.ix_(chosen, h_idx)].max(axis=0)
                anchor_loo_vals.append(loo_vals)
                tune_neg_vals.append(t_row[~t_truth[l_idx]])

            print(f"\n--- k = {k} ---")
            print(
                f"{'scheme':13s} {'g_thr':>7s} | {'P':>6s} {'R':>6s} "
                f"{'F1':>6s} {'F0.5':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s} {'TN':>3s}"
            )
            print("-" * 70)

            for scheme in schemes:
                t_norm = np.zeros_like(t_raw)
                h_norm = np.zeros_like(h_raw)

                for l_idx in range(n_labels):
                    loo = anchor_loo_vals[l_idx]
                    neg = tune_neg_vals[l_idx]
                    if scheme == "raw":
                        t_norm[l_idx] = t_raw[l_idx]
                        h_norm[l_idx] = h_raw[l_idx]
                    elif scheme == "ratio_mean":
                        denom = max(float(np.mean(loo)), eps)
                        t_norm[l_idx] = t_raw[l_idx] / denom
                        h_norm[l_idx] = h_raw[l_idx] / denom
                    elif scheme == "ratio_median":
                        denom = max(float(np.median(loo)), eps)
                        t_norm[l_idx] = t_raw[l_idx] / denom
                        h_norm[l_idx] = h_raw[l_idx] / denom
                    elif scheme == "z_neg":
                        mu = float(np.mean(neg))
                        sd = max(float(np.std(neg)), eps)
                        t_norm[l_idx] = (t_raw[l_idx] - mu) / sd
                        h_norm[l_idx] = (h_raw[l_idx] - mu) / sd
                    elif scheme == "gap":
                        neg_med = float(np.median(neg))
                        loo_med = float(np.median(loo))
                        denom = max(loo_med - neg_med, eps)
                        t_norm[l_idx] = (t_raw[l_idx] - neg_med) / denom
                        h_norm[l_idx] = (h_raw[l_idx] - neg_med) / denom

                thr = best_global_thr(t_norm, t_truth, is_raw=(scheme == "raw"))
                h_preds = h_norm >= thr
                hm = micro_metrics(h_preds, h_truth)
                tn = total_hold_pairs - hm["tp"] - hm["fp"] - hm["fn"]
                print(
                    f"{scheme:13s} {thr:7.3f} | {hm['p']:6.3f} {hm['r']:6.3f} "
                    f"{hm['f1']:6.3f} {hm['f05']:6.4f} {hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d} {tn:3d}"
                )

                if split_name.startswith("Sender-disjoint") and k == 10:
                    if best_sd_k10 is None or hm["f05"] > best_sd_k10[0]:
                        best_sd_k10 = (hm["f05"], scheme, thr, h_preds, h_truth)

    if best_sd_k10 is not None:
        _, b_scheme, b_thr, b_preds, b_truth = best_sd_k10
        print(
            f"\nPer-label holdout metrics for best sender-disjoint scheme at k=10: "
            f"{b_scheme} (global thr={b_thr:.3f})"
        )
        print(f"{'label':28s} {'P':>6s} {'R':>6s} {'F1':>6s} {'TP':>4s} {'FP':>4s} {'FN':>4s}")
        print("-" * 63)
        for i, label in enumerate(LABELS):
            m = micro_metrics(b_preds[i : i + 1], b_truth[i : i + 1])
            print(
                f"{label:28s} {m['p']:6.3f} {m['r']:6.3f} {m['f1']:6.3f}"
                f" {m['tp']:4d} {m['fp']:4d} {m['fn']:4d}"
            )


def run_and_print_experiment_g(
    emails: List[dict],
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    cat_sender_sims: np.ndarray,
    cat_subj_sims: np.ndarray,
    cat_snip_sims: np.ndarray,
    truth: np.ndarray,
    strat_tune_idx: np.ndarray,
    strat_hold_idx: np.ndarray,
) -> None:
    exp_g_weights = (0.5, 0.0, 0.5)  # sender 0.5 / subject 0.0 / snippet 0.5
    hold_target = len(emails) - TUNE_SIZE
    sd_tune_idx, sd_hold_idx = sender_disjoint_split(emails, truth, hold_target, SEED)
    eps = 1e-6

    z_grid = [1.5, 1.75, 2.0, 2.25, 2.5, 2.75, 3.0, 3.2]
    bonus_z_grid = [0.0, 0.5, 1.0, 1.5]
    bonus_thrs = [2.5, 3.0]

    print("\n" + "=" * 98)
    print(
        f"EXPERIMENT G: RECALL RECOVERY UNDER z_neg + ONE GLOBAL THRESHOLD  "
        f"(weights {format_weights(exp_g_weights)}, no per-label tuning)"
    )
    print("=" * 98)

    senders = [(e.get("sender") or "").strip() for e in emails]
    n_labels = len(LABELS)
    pair_sim = weighted_sim_matrix(
        exp_g_weights,
        sender_vecs @ sender_vecs.T,
        subj_vecs @ subj_vecs.T,
        snippet_vecs @ snippet_vecs.T,
    )
    prompt_scores = weighted_sim_matrix(
        exp_g_weights, cat_sender_sims, cat_subj_sims, cat_snip_sims
    )

    splits = [
        ("Stratified 175/75 (seed=42)", strat_tune_idx, strat_hold_idx),
        ("Sender-disjoint (from D)", sd_tune_idx, sd_hold_idx),
    ]

    for split_name, t_idx, h_idx in splits:
        print(f"\n=== SPLIT: {split_name} ({len(t_idx)} tune / {len(h_idx)} holdout) ===")
        t_truth = truth[:, t_idx]
        h_truth = truth[:, h_idx]

        # Exact sender match on holdout against all tuning positives for each label
        hold_sender_match = np.zeros((n_labels, h_idx.size), dtype=np.float64)
        for l_idx in range(n_labels):
            known_senders: Set[str] = {
                senders[int(g)] for g in t_idx if truth[l_idx, g] and senders[int(g)]
            }
            for h_pos, g in enumerate(h_idx):
                if senders[int(g)] and senders[int(g)] in known_senders:
                    hold_sender_match[l_idx, h_pos] = 1.0

        h_z_by_k: Dict[int, np.ndarray] = {}
        for k in (5, 10):
            h_z = np.zeros((n_labels, h_idx.size), dtype=np.float64)
            for l_idx in range(n_labels):
                tune_pos_global = t_idx[truth[l_idx, t_idx]]
                actual_k = min(k, len(tune_pos_global))
                chosen = select_diverse_anchors(
                    tune_pos_global,
                    actual_k,
                    prompt_scores[l_idx],
                    pair_sim,
                )
                t_row = pair_sim[np.ix_(chosen, t_idx)].max(axis=0).astype(np.float64)
                h_row = pair_sim[np.ix_(chosen, h_idx)].max(axis=0).astype(np.float64)
                neg_scores = t_row[~t_truth[l_idx]]
                mu = float(np.mean(neg_scores))
                sd = max(float(np.std(neg_scores)), eps)
                h_z[l_idx] = (h_row - mu) / sd
            h_z_by_k[k] = h_z

            print(f"\n--- Part 1: z_neg threshold curve (k = {k}) ---")
            print(f"{'z_thr':>6s} | {'P':>6s} {'R':>6s} {'F1':>6s} {'F0.5':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s}")
            print("-" * 49)
            for z_thr in z_grid:
                hm = micro_metrics(h_z >= z_thr, h_truth)
                print(
                    f"{z_thr:6.2f} | {hm['p']:6.3f} {hm['r']:6.3f} {hm['f1']:6.3f} "
                    f"{hm['f05']:6.4f} {hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d}"
                )

        # Part 2: Sender bonus in z units at k=10, global z thresholds 2.5 and 3.0
        h_z10 = h_z_by_k[10]
        print(f"\n--- Part 2: sender bonus in z units (k = 10) ---")
        print(
            f"{'z_thr':>6s} {'bonus_z':>7s} | {'P':>6s} {'R':>6s} "
            f"{'F1':>6s} {'F0.5':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s}"
        )
        print("-" * 57)
        for z_thr in bonus_thrs:
            for bz in bonus_z_grid:
                hm = micro_metrics((h_z10 + bz * hold_sender_match) >= z_thr, h_truth)
                print(
                    f"{z_thr:6.2f} {bz:7.2f} | {hm['p']:6.3f} {hm['r']:6.3f} "
                    f"{hm['f1']:6.3f} {hm['f05']:6.4f} {hm['tp']:3d} {hm['fp']:3d} {hm['fn']:3d}"
                )

        # Part 3: Two-tier at k=10 (auto >= 3.0, suggest band 2.0 <= z < 3.0)
        auto_mask = h_z10 >= 3.0
        band_mask = (h_z10 >= 2.0) & (h_z10 < 3.0)
        am = micro_metrics(auto_mask, h_truth)
        band_tp = int(np.count_nonzero(band_mask & h_truth))
        band_fp = int(np.count_nonzero(band_mask & (~h_truth)))
        band_p = band_tp / (band_tp + band_fp) if (band_tp + band_fp) else 0.0

        print(f"\n--- Part 3: two-tier (k = 10, auto z>=3.0, suggest 2.0<=z<3.0) ---")
        print(
            f"AUTO    : P {am['p']:.3f} R {am['r']:.3f} F1 {am['f1']:.3f} F0.5 {am['f05']:.4f} "
            f"(TP {am['tp']:3d} FP {am['fp']:3d} FN {am['fn']:3d})"
        )
        print(
            f"SUGGEST : TP {band_tp:3d} FP {band_fp:3d} band_P {band_p:.3f} "
            f"(total in band: {band_tp + band_fp})"
        )


def main() -> None:
    t0 = time.perf_counter()
    dataset_path = BENCH_DIR / "frozen_emails.json"
    emails = json.loads(dataset_path.read_text(encoding="utf-8"))

    # Exact baseline cache (matches classifier.py / sweep.py behavior)
    baseline_cache = build_cache(emails)
    truth = baseline_cache.truth
    tune_idx, hold_idx = stratified_split(truth, TUNE_SIZE, SEED)
    print(
        f"ANCHORS: {len(emails)} frozen emails, {len(LABELS)} labels | "
        f"split seed={SEED}: {len(tune_idx)} tune / {len(hold_idx)} holdout"
    )

    curr_hold_preds = predict_matrix(CURRENT_CONFIG, baseline_cache)[:, hold_idx]
    best_hold_preds = predict_matrix(BEST_CONFIG, baseline_cache)[:, hold_idx]
    raw_prompt_scores = (
        CURRENT_RAW_SUBJ_W * baseline_cache.subj_sims
        + CURRENT_RAW_SNIP_W * baseline_cache.snippet_sims
    )

    # Separate field embeddings (sender alone, subject alone, snippet alone)
    sender_vecs, subj_vecs, snippet_vecs = embed_fields(emails)
    cat_vecs = l2_normalize_rows(np.stack([get_category_vector(l) for l in LABELS], axis=0))

    cat_sender_sims = cat_vecs @ sender_vecs.T
    cat_subj_sims = cat_vecs @ subj_vecs.T
    cat_snip_sims = cat_vecs @ snippet_vecs.T

    # Compute Exp B first so Exp A and C use its tuning-selected best split,
    # then print sections in A -> B -> C order.
    best_w, b_records, b_plain, b_per_label = run_experiment_b(
        cat_sender_sims,
        cat_subj_sims,
        cat_snip_sims,
        truth,
        tune_idx,
        hold_idx,
    )

    run_and_print_experiment_a(
        best_w,
        sender_vecs,
        subj_vecs,
        snippet_vecs,
        cat_sender_sims,
        cat_subj_sims,
        cat_snip_sims,
        raw_prompt_scores,
        truth,
        tune_idx,
        hold_idx,
        curr_hold_preds,
        best_hold_preds,
    )
    print_experiment_b(best_w, b_records, b_plain, b_per_label)
    run_and_print_experiment_c(
        emails,
        best_w,
        sender_vecs,
        subj_vecs,
        snippet_vecs,
        cat_sender_sims,
        cat_subj_sims,
        cat_snip_sims,
        truth,
        tune_idx,
        hold_idx,
    )
    run_and_print_experiment_d(
        emails,
        sender_vecs,
        subj_vecs,
        snippet_vecs,
        cat_sender_sims,
        cat_subj_sims,
        cat_snip_sims,
        truth,
    )
    run_and_print_experiment_e(
        emails,
        sender_vecs,
        subj_vecs,
        snippet_vecs,
        cat_sender_sims,
        cat_subj_sims,
        cat_snip_sims,
        truth,
        tune_idx,
        hold_idx,
    )
    run_and_print_experiment_f(
        emails,
        sender_vecs,
        subj_vecs,
        snippet_vecs,
        cat_sender_sims,
        cat_subj_sims,
        cat_snip_sims,
        truth,
        tune_idx,
        hold_idx,
    )
    run_and_print_experiment_g(
        emails,
        sender_vecs,
        subj_vecs,
        snippet_vecs,
        cat_sender_sims,
        cat_subj_sims,
        cat_snip_sims,
        truth,
        tune_idx,
        hold_idx,
    )

    elapsed = time.perf_counter() - t0
    print(f"\nTotal runtime: {elapsed:.2f}s")


if __name__ == "__main__":
    main()
