"""Parameter sweep for the zero-shot email classifier on the frozen 250-email set.

Precomputes all embeddings and per-label component scores once, verifies that the
parameterized scoring math reproduces the current classifier exactly on the full
250-email set, then runs:
  (a) One-at-a-time sensitivity sweep over each knob
  (b) Uniform random search (20,000 configs, seed 42)
  (c) Coordinate refinement around the best random config

Objective: micro F0.5 (precision-weighted) on a stratified 175-email tuning split,
with a 75-email holdout split to flag overfitting.

Run from ml-service/ with the venv active:
    python benchmark/sweep.py
"""

from dataclasses import dataclass
import json
import sys
import time
from pathlib import Path
from typing import Dict, List, Tuple

import numpy as np

# classifier.py lives one folder up from benchmark/
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from classifier import (  # noqa: E402
    embed_emails,
    get_category_vector,
    get_negative_vectors,
    get_state_vectors,
)

# Same 7 labels as benchmark/run_benchmark.py
LABELS: List[str] = [
    "job applications",
    "school",
    "appointments",
    "social media notifications",
    "verification codes",
    "promotional emails",
    "job alerts",
]

# Expected full-set counts for current config (sanity check gate)
EXPECTED_TP = 159
EXPECTED_FP = 191
EXPECTED_FN = 157

# Knob definitions: (name, low, high, current)
KNOB_SPECS: List[Tuple[str, float, float, float]] = [
    ("threshold", 0.10, 0.35, 0.22),
    ("subject_weight", 0.30, 0.90, 0.60),  # snippet_weight = 1.0 - subject_weight
    ("promo_baseline", 0.20, 0.50, 0.35),
    ("metadata_promo_weight", 0.00, 0.12, 0.06),
    ("solicitation_penalty_weight", 0.00, 0.12, 0.06),
    ("anchor_mask_threshold", 0.30, 0.60, 0.45),
    ("negative_noise_floor", 0.30, 0.60, 0.42),
    ("negative_margin", 0.00, 0.20, 0.08),
    ("affinity_divisor", 0.05, 0.30, 0.15),  # 0.15 divisor in classifier.py
    ("state_bias_scale", 0.00, 1.00, 0.40),  # 0.4 multiplier in classifier.py
]

KNOB_NAMES: List[str] = [k[0] for k in KNOB_SPECS]
KNOB_LOWS: np.ndarray = np.array([k[1] for k in KNOB_SPECS], dtype=np.float64)
KNOB_HIGHS: np.ndarray = np.array([k[2] for k in KNOB_SPECS], dtype=np.float64)
CURRENT_CONFIG: np.ndarray = np.array([k[3] for k in KNOB_SPECS], dtype=np.float64)

SEED = 42
TUNE_SIZE = 175
RANDOM_TRIALS = 20_000
OAT_STEPS = 51
REFINE_STEP_FRACS = [0.10, 0.04, 0.015, 0.005]
REFINE_GRID_POINTS = 11  # points centered at current value per pass
TOP_K = 10


@dataclass
class CachedComponents:
    """Precomputed arrays for pure-numpy scoring across all 7 labels and N emails."""

    subj_sims: np.ndarray  # (L, N)
    snippet_sims: np.ndarray  # (L, N)
    state_biases: np.ndarray  # (N,)
    neg_max_per_anchor: np.ndarray  # (A, N) max(subj_neg, snippet_neg) per anchor
    anchor_affinities: np.ndarray  # (L, A)
    promo_affinities: np.ndarray  # (L,)
    is_promotional: np.ndarray  # (N,) bool
    truth: np.ndarray  # (L, N) bool

    def subset(self, indices: np.ndarray) -> "CachedComponents":
        return CachedComponents(
            subj_sims=self.subj_sims[:, indices],
            snippet_sims=self.snippet_sims[:, indices],
            state_biases=self.state_biases[indices],
            neg_max_per_anchor=self.neg_max_per_anchor[:, indices],
            anchor_affinities=self.anchor_affinities,
            promo_affinities=self.promo_affinities,
            is_promotional=self.is_promotional[indices],
            truth=self.truth[:, indices],
        )


def build_cache(emails: List[dict]) -> CachedComponents:
    """Embed emails once and precompute all dot-product components."""
    subj_vecs, snippet_vecs = embed_emails(emails)
    neg_vecs = get_negative_vectors()
    v_promo, v_completed = get_state_vectors()
    cat_vecs = np.stack([get_category_vector(label) for label in LABELS], axis=0)

    # Field similarities: (L, N)
    subj_sims = cat_vecs @ subj_vecs.T
    snippet_sims = cat_vecs @ snippet_vecs.T

    # Pragmatic state bias mirrors classifier.py: (subj @ v_completed) - (subj @ v_promo)
    state_biases = (subj_vecs @ v_completed) - (subj_vecs @ v_promo)

    # Negative anchor similarities per email: (A, N).
    # Taking max over (subject, snippet) per anchor first is equivalent to
    # max(max_active(subj_neg), max_active(snippet_neg)) in classifier.py.
    subj_neg = neg_vecs @ subj_vecs.T
    snippet_neg = neg_vecs @ snippet_vecs.T
    neg_max_per_anchor = np.maximum(subj_neg, snippet_neg)

    # Label-to-anchor and label-to-promo affinities: (L, A) and (L,)
    anchor_affinities = cat_vecs @ neg_vecs.T
    promo_affinities = cat_vecs @ v_promo

    is_promotional = np.array([bool(e.get("is_promotional", False)) for e in emails], dtype=bool)
    truth = np.array(
        [[label in e["labels"] for e in emails] for label in LABELS],
        dtype=bool,
    )

    return CachedComponents(
        subj_sims=subj_sims,
        snippet_sims=snippet_sims,
        state_biases=state_biases,
        neg_max_per_anchor=neg_max_per_anchor,
        anchor_affinities=anchor_affinities,
        promo_affinities=promo_affinities,
        is_promotional=is_promotional,
        truth=truth,
    )


def predict_matrix(cfg: np.ndarray, cache: CachedComponents) -> np.ndarray:
    """Parameterized mirror of classifier.classify_with_vectors. Returns (L, N) bool."""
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

    # Mirrors: affinity_delta = np.clip((promo_affinity - PROMOTIONAL_AFFINITY_BASELINE) / 0.15, -1.0, 1.0)
    affinity_delta = np.clip(
        (cache.promo_affinities - promo_baseline) / affinity_divisor,
        -1.0,
        1.0,
    )  # (L,)

    # Mirrors: raw_sims = (w_subj * (subj_vecs @ cat_vec)) + (w_snippet * (snippet_vecs @ cat_vec))
    raw_sims = (subject_weight * cache.subj_sims) + (snippet_weight * cache.snippet_sims)

    # Mirrors: meta_adj = METADATA_PROMO_WEIGHT * affinity_delta if is_promotional else 0.0
    meta_adj = metadata_promo_weight * affinity_delta[:, None] * cache.is_promotional[None, :]

    # Mirrors: state_adj = affinity_delta * min(SOLICITATION_PENALTY_WEIGHT, -state_bias * 0.4)
    # when is_promotional and state_bias < 0 else 0.0
    neg_state_mask = (cache.is_promotional & (cache.state_biases < 0))[None, :]
    state_mag = np.minimum(solicitation_penalty_weight, (-cache.state_biases) * state_bias_scale)[None, :]
    state_adj = np.where(neg_state_mask, affinity_delta[:, None] * state_mag, 0.0)

    effective_score = raw_sims + meta_adj + state_adj

    # Mirrors: active_mask = anchor_affinities < ANCHOR_MASK_THRESHOLD
    active_mask = cache.anchor_affinities < anchor_mask_threshold  # (L, A)
    has_active_neg = active_mask.any(axis=1)  # (L,)
    masked_negs = np.where(active_mask[:, :, None], cache.neg_max_per_anchor[None, :, :], -np.inf)
    max_negs = np.where(has_active_neg[:, None], masked_negs.max(axis=1), 0.0)

    # Mirrors: is_noise = has_active_neg and (max_neg >= NEGATIVE_NOISE_FLOOR) and (max_neg >= effective_score + NEGATIVE_MARGIN)
    is_noise = (
        has_active_neg[:, None]
        & (max_negs >= negative_noise_floor)
        & (max_negs >= effective_score + negative_margin)
    )
    return (effective_score >= threshold) & (~is_noise)


def micro_metrics(preds: np.ndarray, truth: np.ndarray) -> Dict[str, float]:
    """Compute micro TP, FP, FN, precision, recall, F1, and F0.5."""
    tp = int(np.count_nonzero(preds & truth))
    fp = int(np.count_nonzero(preds & (~truth)))
    fn = int(np.count_nonzero((~preds) & truth))
    p = tp / (tp + fp) if (tp + fp) else 0.0
    r = tp / (tp + fn) if (tp + fn) else 0.0
    f1 = (2.0 * p * r / (p + r)) if (p + r) else 0.0
    # F_beta with beta = 0.5 -> beta^2 = 0.25
    f05 = (1.25 * p * r / (0.25 * p + r)) if (0.25 * p + r) else 0.0
    return {"tp": tp, "fp": fp, "fn": fn, "p": p, "r": r, "f1": f1, "f05": f05}


def evaluate(cfg: np.ndarray, cache: CachedComponents) -> Dict[str, float]:
    return micro_metrics(predict_matrix(cfg, cache), cache.truth)


def stratified_split(truth: np.ndarray, tune_size: int, seed: int) -> Tuple[np.ndarray, np.ndarray]:
    """Deterministic approximate stratified split for multi-label emails.

    Each email is assigned to a single stratum equal to its RAREST positive label
    (by total frequency across the dataset), or '__none__' if it has zero labels.
    This prioritizes preserving scarce labels in both splits. Each stratum is
    shuffled with `seed` and split at the target tuning ratio; any rounding drift
    from exact `tune_size` is adjusted by moving emails between splits from the
    largest strata.
    """
    n_labels, n_emails = truth.shape
    label_counts = truth.sum(axis=1)

    strata: Dict[str, List[int]] = {}
    for idx in range(n_emails):
        pos = np.flatnonzero(truth[:, idx])
        if pos.size == 0:
            key = "__none__"
        else:
            rarest = int(pos[np.argmin(label_counts[pos])])
            key = LABELS[rarest]
        strata.setdefault(key, []).append(idx)

    rng = np.random.default_rng(seed)
    tune_ratio = tune_size / n_emails
    tune_buckets: List[List[int]] = []
    hold_buckets: List[List[int]] = []

    for key in sorted(strata.keys()):
        bucket = list(strata[key])
        rng.shuffle(bucket)
        n_tune_bucket = int(round(len(bucket) * tune_ratio))
        tune_buckets.append(bucket[:n_tune_bucket])
        hold_buckets.append(bucket[n_tune_bucket:])

    # Fix any rounding difference so len(tune_idx) == tune_size exactly
    current_tune = sum(len(b) for b in tune_buckets)
    while current_tune < tune_size:
        largest = max(range(len(hold_buckets)), key=lambda i: len(hold_buckets[i]))
        tune_buckets[largest].append(hold_buckets[largest].pop())
        current_tune += 1
    while current_tune > tune_size:
        largest = max(range(len(tune_buckets)), key=lambda i: len(tune_buckets[i]))
        hold_buckets[largest].append(tune_buckets[largest].pop())
        current_tune -= 1

    tune_idx = np.sort(np.array([i for b in tune_buckets for i in b], dtype=int))
    hold_idx = np.sort(np.array([i for b in hold_buckets for i in b], dtype=int))
    return tune_idx, hold_idx


def format_cfg(cfg: np.ndarray) -> str:
    return " ".join(f"{name}={val:.4f}" for name, val in zip(KNOB_NAMES, cfg))


def print_per_label_comparison(
    current_preds: np.ndarray,
    best_preds: np.ndarray,
    truth: np.ndarray,
) -> None:
    print("\n=== PER-LABEL COMPARISON (full 250 emails: current vs best) ===")
    print(
        f"{'label':28s} | {'CURR P':>6s} {'R':>6s} {'F1':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s}"
        f" | {'BEST P':>6s} {'R':>6s} {'F1':>6s} {'TP':>3s} {'FP':>3s} {'FN':>3s}"
    )
    print("-" * 103)
    for i, label in enumerate(LABELS):
        cm = micro_metrics(current_preds[i : i + 1], truth[i : i + 1])
        bm = micro_metrics(best_preds[i : i + 1], truth[i : i + 1])
        print(
            f"{label:28s} | {cm['p']:6.3f} {cm['r']:6.3f} {cm['f1']:6.3f} {cm['tp']:3d} {cm['fp']:3d} {cm['fn']:3d}"
            f" | {bm['p']:6.3f} {bm['r']:6.3f} {bm['f1']:6.3f} {bm['tp']:3d} {bm['fp']:3d} {bm['fn']:3d}"
        )
    cm_all = micro_metrics(current_preds, truth)
    bm_all = micro_metrics(best_preds, truth)
    print("-" * 103)
    print(
        f"{'OVERALL (micro)':28s} | {cm_all['p']:6.3f} {cm_all['r']:6.3f} {cm_all['f1']:6.3f}"
        f" {cm_all['tp']:3d} {cm_all['fp']:3d} {cm_all['fn']:3d}"
        f" | {bm_all['p']:6.3f} {bm_all['r']:6.3f} {bm_all['f1']:6.3f}"
        f" {bm_all['tp']:3d} {bm_all['fp']:3d} {bm_all['fn']:3d}"
    )
    print(f"OVERALL micro F0.5: current {cm_all['f05']:.4f}  best {bm_all['f05']:.4f}")


def main() -> None:
    t0 = time.perf_counter()
    dataset_path = Path(__file__).resolve().parent / "frozen_emails.json"
    emails = json.loads(dataset_path.read_text(encoding="utf-8"))

    # 1. Precompute once
    full_cache = build_cache(emails)

    # Sanity check against current classifier output on full 250-email set
    sanity = evaluate(CURRENT_CONFIG, full_cache)
    print(
        f"SANITY CHECK (full {len(emails)} emails): "
        f"F1 {sanity['f1']:.3f}  F0.5 {sanity['f05']:.4f}  "
        f"P {sanity['p']:.3f}  R {sanity['r']:.3f}  "
        f"TP {sanity['tp']}  FP {sanity['fp']}  FN {sanity['fn']}"
    )
    if (sanity["tp"], sanity["fp"], sanity["fn"]) != (EXPECTED_TP, EXPECTED_FP, EXPECTED_FN):
        print(
            f"ERROR: Sanity check mismatch! Expected "
            f"TP {EXPECTED_TP} FP {EXPECTED_FP} FN {EXPECTED_FN}. Aborting.",
            file=sys.stderr,
        )
        sys.exit(1)

    # 2. Stratified 175 tuning / 75 holdout split
    tune_idx, hold_idx = stratified_split(full_cache.truth, TUNE_SIZE, SEED)
    tune_cache = full_cache.subset(tune_idx)
    hold_cache = full_cache.subset(hold_idx)

    print(
        f"\nSPLIT (seed={SEED}, rarest-label stratified): "
        f"{len(tune_idx)} tuning / {len(hold_idx)} holdout"
    )
    curr_tune = evaluate(CURRENT_CONFIG, tune_cache)
    curr_hold = evaluate(CURRENT_CONFIG, hold_cache)
    print(
        f"CURRENT CONFIG  "
        f"TUNE: F0.5 {curr_tune['f05']:.4f} F1 {curr_tune['f1']:.3f} "
        f"P {curr_tune['p']:.3f} R {curr_tune['r']:.3f} "
        f"(TP {curr_tune['tp']} FP {curr_tune['fp']} FN {curr_tune['fn']}) | "
        f"HOLD: F0.5 {curr_hold['f05']:.4f} F1 {curr_hold['f1']:.3f} "
        f"P {curr_hold['p']:.3f} R {curr_hold['r']:.3f} "
        f"(TP {curr_hold['tp']} FP {curr_hold['fp']} FN {curr_hold['fn']})"
    )

    # 3. Stage (a): One-at-a-time sensitivity on tuning set
    print(f"\n=== STAGE (a): ONE-AT-A-TIME SENSITIVITY (tuning set, {OAT_STEPS} steps/knob) ===")
    print(f"{'knob':28s} {'curr':>7s} {'best':>7s} {'best F0.5':>9s} {'min F0.5':>9s} {'max F0.5':>9s} {'spread':>8s}")
    print("-" * 85)
    for k_idx, (name, lo, hi, curr_val) in enumerate(KNOB_SPECS):
        values = np.linspace(lo, hi, OAT_STEPS)
        scores = np.empty(OAT_STEPS, dtype=np.float64)
        trial = CURRENT_CONFIG.copy()
        for j, v in enumerate(values):
            trial[k_idx] = v
            scores[j] = evaluate(trial, tune_cache)["f05"]
        best_j = int(np.argmax(scores))
        s_min = float(scores.min())
        s_max = float(scores.max())
        print(
            f"{name:28s} {curr_val:7.4f} {values[best_j]:7.4f} "
            f"{scores[best_j]:9.4f} {s_min:9.4f} {s_max:9.4f} {s_max - s_min:8.4f}"
        )

    # 4. Stage (b): Uniform random search
    print(f"\n=== STAGE (b): RANDOM SEARCH ({RANDOM_TRIALS} configs, seed={SEED}) ===")
    rng = np.random.default_rng(SEED)
    samples = rng.uniform(KNOB_LOWS, KNOB_HIGHS, size=(RANDOM_TRIALS, len(KNOB_SPECS)))
    tune_f05s = np.empty(RANDOM_TRIALS, dtype=np.float64)
    for i in range(RANDOM_TRIALS):
        tune_f05s[i] = evaluate(samples[i], tune_cache)["f05"]

    top_order = np.argsort(tune_f05s)[::-1]
    candidates: List[Tuple[float, np.ndarray, str]] = [
        (float(tune_f05s[idx]), samples[idx].copy(), "random")
        for idx in top_order[:TOP_K]
    ]
    best_rand_score, best_rand_cfg, _ = candidates[0]
    print(f"Best random config tuning F0.5: {best_rand_score:.4f}")

    # 5. Stage (c): Coordinate refinement around best random config
    print(f"\n=== STAGE (c): COORDINATE REFINEMENT ({len(REFINE_STEP_FRACS)} passes) ===")
    refined_cfg = best_rand_cfg.copy()
    refined_score = best_rand_score
    for p_idx, frac in enumerate(REFINE_STEP_FRACS, start=1):
        improved_this_pass = False
        for k_idx in range(len(KNOB_SPECS)):
            span = (KNOB_HIGHS[k_idx] - KNOB_LOWS[k_idx]) * frac
            lo = max(KNOB_LOWS[k_idx], refined_cfg[k_idx] - span)
            hi = min(KNOB_HIGHS[k_idx], refined_cfg[k_idx] + span)
            grid = np.linspace(lo, hi, REFINE_GRID_POINTS)
            trial = refined_cfg.copy()
            for v in grid:
                trial[k_idx] = v
                score = evaluate(trial, tune_cache)["f05"]
                if score > refined_score:
                    refined_score = score
                    refined_cfg = trial.copy()
                    improved_this_pass = True
        print(
            f"Pass {p_idx} (step_frac={frac:.3f}): tuning F0.5 {refined_score:.4f}"
            f"{'' if improved_this_pass else ' (no gain)'}"
        )

    if refined_score > best_rand_score:
        candidates.append((refined_score, refined_cfg.copy(), "refined"))
    candidates.sort(key=lambda item: item[0], reverse=True)
    top_candidates = candidates[:TOP_K]

    # 6. Top 10 configs with holdout metrics and overfit flag
    print(f"\n=== TOP {TOP_K} CONFIGS BY TUNING F0.5 ===")
    print(
        f"{'#':>2s} {'src':7s} {'tuneF0.5':>8s} | {'holdF0.5':>8s} {'holdF1':>7s} "
        f"{'holdP':>6s} {'holdR':>6s} {'flag':>14s}"
    )
    print("-" * 68)
    for rank, (t_f05, cfg, src) in enumerate(top_candidates, start=1):
        hm = evaluate(cfg, hold_cache)
        flag = "LIKELY OVERFIT" if hm["f05"] < curr_hold["f05"] else ""
        print(
            f"{rank:2d} {src:7s} {t_f05:8.4f} | {hm['f05']:8.4f} {hm['f1']:7.3f} "
            f"{hm['p']:6.3f} {hm['r']:6.3f} {flag:>14s}"
        )

    best_tune_f05, best_cfg, best_src = top_candidates[0]
    best_hold = evaluate(best_cfg, hold_cache)
    print(f"\nBEST CONFIG (#1, {best_src}):")
    print(f"  {format_cfg(best_cfg)}")
    print(
        f"  TUNE F0.5 {best_tune_f05:.4f} | "
        f"HOLD F0.5 {best_hold['f05']:.4f} F1 {best_hold['f1']:.3f} "
        f"P {best_hold['p']:.3f} R {best_hold['r']:.3f}"
    )

    # 7. Per-label full-set comparison: current vs best
    current_full_preds = predict_matrix(CURRENT_CONFIG, full_cache)
    best_full_preds = predict_matrix(best_cfg, full_cache)
    print_per_label_comparison(current_full_preds, best_full_preds, full_cache.truth)

    elapsed = time.perf_counter() - t0
    print(f"\nTotal runtime: {elapsed:.2f}s")


if __name__ == "__main__":
    main()
