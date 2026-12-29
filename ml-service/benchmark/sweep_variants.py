"""Local embedding sweep comparing product-realistic variants vs supervised ceilings.

Self-contained benchmark script (only imports classifier/embedder from ml-service/).
Evaluates on BOTH splits:
  - stratified (175 tuning / 75 holdout, seed 42)
  - sender_disjoint (whole sender groups assigned to holdout, seed 42)

PRODUCT-REALISTIC vs CEILING KEY:
  [REALISTIC]  Uses k<=30 anchors (or user-provided examples), dual-path content
               fallback, negative anchors, or generic email metadata flags.
  [CEILING]    Uses ALL tuning positives and/or ground-truth tuning negatives
               (all-positives anchor bank, supervised LR/SVC, kNN, full centroid,
               or ensemble mixing supervised LR probabilities).

Variants:
  (1) Anchor sweep: k in [5, 10, 15, 20, 30, 'all'], weights (0.5,0,0.5) and
      (0.33,0.33,0.34), global z_thr in [1.5..3.0 step 0.25], with/without
      Gmail is_promotional flag override for the promo-flag label.
  (2) Dual-path: unseen sender in tuning -> content-only (0, 0.5, 0.5) z_neg;
      otherwise base (0.5, 0, 0.5) z_neg.
  (3) Negative anchors: z_pos - alpha * z_negmax (alpha in [0.25, 0.5, 1.0]),
      10 maximin diverse negative anchors per label.
  (4) Supervised ceilings: LogisticRegression, LinearSVC, cosine kNN (k=1/3/5),
      and full positive centroid cosine z.
  (5) Ensembles: rank-normalized anchor-z + supervised LR prob [CEILING];
      anchor-z + Gmail promo flag bonus in [0.5, 1.0, 1.5] z [REALISTIC].

Run from ml-service/ with the venv active:
    python benchmark/sweep_variants.py
"""

import json
import math
import sys
import time
from pathlib import Path
from typing import Dict, List, Set, Tuple

import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.svm import LinearSVC

BENCH_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH_DIR.parent))

from classifier import get_category_vector  # noqa: E402
from embedder import get_embedder  # noqa: E402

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

SEED = 42
TUNE_SIZE = 175
EPS = 1e-6

# Data-only flag: which label corresponds to Gmail's built-in promotional flag
PROMO_FLAG_LABEL = "promotional emails"
PROMO_FLAG_IDX = LABELS.index(PROMO_FLAG_LABEL)

BASE_WEIGHTS = (0.5, 0.0, 0.5)
CONTENT_WEIGHTS = (0.0, 0.5, 0.5)
V1_WEIGHT_SETS: List[Tuple[float, float, float]] = [
    (0.5, 0.0, 0.5),
    (0.33, 0.33, 0.34),
]
K_GRID = [5, 10, 15, 20, 30, "all"]
Z_THRS = [round(x, 2) for x in np.arange(1.5, 3.001, 0.25)]
CENTROID_Z_THRS = [round(x, 2) for x in np.arange(1.0, 3.001, 0.25)]
NEG_ALPHAS = [0.25, 0.5, 1.0]
NEG_K = 10
PROB_THRS = [0.3, 0.4, 0.5, 0.6, 0.7]
SVC_CS = [0.1, 1.0, 10.0]
SVC_THRS = [-0.5, 0.0, 0.5, 1.0, 1.5, 2.0]
LR_CS = [0.1, 1.0, 10.0]
KNN_KS = [1, 3, 5]
ENS_THRS = [0.65, 0.70, 0.75, 0.80, 0.85, 0.90]
FLAG_BONUSES = [0.5, 1.0, 1.5]


# ----------------------------------------------------------------------
# Inlined helpers for variant sweep
# ----------------------------------------------------------------------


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


def weighted_sim_matrix(
    weights: Tuple[float, float, float],
    s_sim: np.ndarray,
    u_sim: np.ndarray,
    b_sim: np.ndarray,
) -> np.ndarray:
    ws, wu, wb = weights
    return (ws * s_sim) + (wu * u_sim) + (wb * b_sim)


def concat_weighted_embeddings(
    sender_vecs: np.ndarray,
    subj_vecs: np.ndarray,
    snippet_vecs: np.ndarray,
    weights: Tuple[float, float, float],
) -> np.ndarray:
    """Concatenate field vectors scaled by sqrt(w) so dot product matches weighted sim."""
    ws, wu, wb = weights
    parts = []
    if ws > 0:
        parts.append(sender_vecs * math.sqrt(ws))
    if wu > 0:
        parts.append(subj_vecs * math.sqrt(wu))
    if wb > 0:
        parts.append(snippet_vecs * math.sqrt(wb))
    return np.concatenate(parts, axis=1)


def rank_normalize_row(scores: np.ndarray) -> np.ndarray:
    """Map scores in one label row to percentile ranks in [0, 1] (average rank for ties)."""
    n = scores.size
    if n <= 1:
        return np.full(n, 0.5, dtype=np.float64)
    order = np.argsort(scores, kind="mergesort")
    sorted_s = scores[order]
    ranks = np.empty(n, dtype=np.float64)
    i = 0
    while i < n:
        j = i
        while j + 1 < n and sorted_s[j + 1] == sorted_s[i]:
            j += 1
        avg_r = 0.5 * (i + j)
        ranks[order[i : j + 1]] = avg_r / (n - 1)
        i = j + 1
    return ranks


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


def stratified_split(truth: np.ndarray, tune_size: int, seed: int) -> Tuple[np.ndarray, np.ndarray]:
    """Deterministic approximate stratified split for multi-label emails.

    Each email is assigned to a single stratum equal to its RAREST positive label
    (by total frequency across the dataset), or '__none__' if it has zero labels.
    """
    _, n_emails = truth.shape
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


def sender_disjoint_split(
    emails: List[dict],
    truth: np.ndarray,
    hold_target: int,
    seed: int,
) -> Tuple[np.ndarray, np.ndarray]:
    """Deterministic sender-disjoint split (no sender appears in both splits)."""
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
        remaining = total_pos - (hold_pos + grp_pos)
        return bool(np.all(remaining >= 1))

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

    for key in sender_keys:
        if key in hold_set:
            continue
        if hold_count >= hold_target:
            break
        idxs = groups[key]
        if not can_move_to_hold(key):
            continue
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


def select_diverse_anchors(
    pos_indices: np.ndarray,
    k: int,
    prompt_scores_all: np.ndarray,
    pair_sim: np.ndarray,
) -> np.ndarray:
    """Deterministic maximin diversity anchor selection from candidate indices."""
    if pos_indices.size <= k:
        return pos_indices.copy()

    seed_pos = int(pos_indices[int(np.argmax(prompt_scores_all[pos_indices]))])
    chosen: List[int] = [seed_pos]
    remaining: List[int] = [int(i) for i in pos_indices if int(i) != seed_pos]

    while len(chosen) < k and remaining:
        max_to_chosen = pair_sim[np.ix_(remaining, chosen)].max(axis=1)
        next_local = int(np.argmin(max_to_chosen))
        chosen.append(remaining.pop(next_local))

    return np.array(chosen, dtype=int)


def score_z_neg(
    pair_sim: np.ndarray,
    anchors_by_label: List[np.ndarray],
    truth: np.ndarray,
    t_idx: np.ndarray,
    agg_mode: str = "max",
) -> np.ndarray:
    """Score ALL emails (L, N) normalized by each label's tuning-negative mean/std."""
    n_labels = len(LABELS)
    n_emails = pair_sim.shape[0]
    t_truth = truth[:, t_idx]
    z_all = np.zeros((n_labels, n_emails), dtype=np.float64)

    for l_idx in range(n_labels):
        chosen = anchors_by_label[l_idx]
        sim_sub = pair_sim[chosen, :]
        if agg_mode == "max" or sim_sub.shape[0] == 1:
            all_row = sim_sub.max(axis=0).astype(np.float64)
        else:
            top2 = np.partition(sim_sub, -2, axis=0)[-2:, :]
            all_row = top2.mean(axis=0).astype(np.float64)
        neg_scores = all_row[t_idx][~t_truth[l_idx]]
        mu = float(np.mean(neg_scores))
        sd = max(float(np.std(neg_scores)), EPS)
        z_all[l_idx] = (all_row - mu) / sd

    return z_all


# ----------------------------------------------------------------------
# Benchmark runners
# ----------------------------------------------------------------------


def record_variant(
    name: str,
    tag: str,
    preds_by_split: Dict[str, np.ndarray],
    splits: List[Tuple[str, np.ndarray, np.ndarray]],
    truth: np.ndarray,
    registry: List[dict],
) -> None:
    row_data: Dict[str, dict] = {}
    total_err = 0
    for sn, _, hi in splits:
        hm = micro_metrics(preds_by_split[sn], truth[:, hi])
        err = hm["fp"] + hm["fn"]
        total_err += err
        row_data[sn] = {**hm, "err": err}
    registry.append({"name": name, "tag": tag, "splits": row_data, "total_err": total_err})


def pick_anchors_k(
    pair_sim: np.ndarray,
    prompt_scores: np.ndarray,
    truth: np.ndarray,
    t_idx: np.ndarray,
    k_spec,
) -> List[np.ndarray]:
    out: List[np.ndarray] = []
    for l_idx in range(len(LABELS)):
        pos_g = t_idx[truth[l_idx, t_idx]]
        if k_spec == "all" or len(pos_g) <= int(k_spec):
            out.append(pos_g.copy())
        else:
            out.append(
                select_diverse_anchors(pos_g, int(k_spec), prompt_scores[l_idx], pair_sim)
            )
    return out


def apply_promo_override(
    preds: np.ndarray,
    hold_promo_flag: np.ndarray,
) -> np.ndarray:
    out = preds.copy()
    out[PROMO_FLAG_IDX] = out[PROMO_FLAG_IDX] | hold_promo_flag
    return out


def main() -> None:
    t0 = time.perf_counter()
    dataset_path = BENCH_DIR / "frozen_emails.json"
    emails = json.loads(dataset_path.read_text(encoding="utf-8"))
    senders = [(e.get("sender") or "").strip() for e in emails]
    is_promo_all = np.array([bool(e.get("is_promotional", False)) for e in emails], dtype=bool)
    truth = np.array(
        [[label in e["labels"] for e in emails] for label in LABELS],
        dtype=bool,
    )

    strat_t, strat_h = stratified_split(truth, TUNE_SIZE, SEED)
    hold_target = len(emails) - TUNE_SIZE
    sd_t, sd_h = sender_disjoint_split(emails, truth, hold_target, SEED)
    splits: List[Tuple[str, np.ndarray, np.ndarray]] = [
        ("stratified", strat_t, strat_h),
        ("sender_disjoint", sd_t, sd_h),
    ]

    print(
        f"VARIANT SWEEP: {len(emails)} frozen emails, {len(LABELS)} labels | MiniLM\n"
        f"  stratified:      {len(strat_t)} tune / {len(strat_h)} holdout\n"
        f"  sender_disjoint: {len(sd_t)} tune / {len(sd_h)} holdout"
    )

    # Embed separate fields + label prompt vectors once
    sender_vecs, subj_vecs, snippet_vecs = embed_fields(emails)
    cat_vecs = l2_normalize_rows(np.stack([get_category_vector(l) for l in LABELS], axis=0))

    pair_sender = sender_vecs @ sender_vecs.T
    pair_subj = subj_vecs @ subj_vecs.T
    pair_snip = snippet_vecs @ snippet_vecs.T
    cat_sender = cat_vecs @ sender_vecs.T
    cat_subj = cat_vecs @ subj_vecs.T
    cat_snip = cat_vecs @ snippet_vecs.T

    def get_sims(w: Tuple[float, float, float]) -> Tuple[np.ndarray, np.ndarray]:
        return (
            weighted_sim_matrix(w, pair_sender, pair_subj, pair_snip),
            weighted_sim_matrix(w, cat_sender, cat_subj, cat_snip),
        )

    registry: List[dict] = []
    n_labels = len(LABELS)

    # ------------------------------------------------------------------
    # (1) Anchor sweep: k x weights x z_thr x promo-flag override
    # ------------------------------------------------------------------
    base_z_k10: Dict[str, np.ndarray] = {}
    base_z_kall: Dict[str, np.ndarray] = {}

    for w in V1_WEIGHT_SETS:
        p_sim, c_sim = get_sims(w)
        w_tag = f"{w[0]:.2f}/{w[1]:.2f}/{w[2]:.2f}"
        for k_spec in K_GRID:
            tag = "[CEILING]" if k_spec == "all" else "[REALISTIC]"
            z_by_split: Dict[str, np.ndarray] = {}
            for sn, ti, hi in splits:
                anc = pick_anchors_k(p_sim, c_sim, truth, ti, k_spec)
                z_all = score_z_neg(p_sim, anc, truth, ti, agg_mode="max")
                z_by_split[sn] = z_all[:, hi]

            if w == BASE_WEIGHTS and k_spec == 10:
                base_z_k10 = z_by_split
            if w == BASE_WEIGHTS and k_spec == "all":
                base_z_kall = z_by_split

            for thr in Z_THRS:
                raw_preds = {sn: z_by_split[sn] >= thr for sn, _, _ in splits}
                record_variant(
                    f"(1) anc({w_tag}) k={k_spec} z>={thr:.2f}",
                    tag,
                    raw_preds,
                    splits,
                    truth,
                    registry,
                )
                ovr_preds = {
                    sn: apply_promo_override(raw_preds[sn], is_promo_all[hi])
                    for sn, _, hi in splits
                }
                record_variant(
                    f"(1) anc({w_tag}) k={k_spec} z>={thr:.2f} +pflag",
                    tag,
                    ovr_preds,
                    splits,
                    truth,
                    registry,
                )

    # ------------------------------------------------------------------
    # (2) Dual-path: unseen sender in tuning -> content-only (0, 0.5, 0.5)
    # ------------------------------------------------------------------
    c_pair_sim, c_prompt_sim = get_sims(CONTENT_WEIGHTS)
    for k_spec in (10, "all"):
        tag = "[CEILING]" if k_spec == "all" else "[REALISTIC]"
        dp_z_by_split: Dict[str, np.ndarray] = {}
        for sn, ti, hi in splits:
            c_anc = pick_anchors_k(c_pair_sim, c_prompt_sim, truth, ti, k_spec)
            c_z = score_z_neg(c_pair_sim, c_anc, truth, ti, agg_mode="max")[:, hi]
            b_z = base_z_k10[sn] if k_spec == 10 else base_z_kall[sn]

            comb = b_z.copy()
            for l_idx in range(n_labels):
                seen_senders: Set[str] = {
                    senders[int(g)] for g in ti if truth[l_idx, g] and senders[int(g)]
                }
                for h_pos, g in enumerate(hi):
                    if not (senders[int(g)] and senders[int(g)] in seen_senders):
                        comb[l_idx, h_pos] = c_z[l_idx, h_pos]
            dp_z_by_split[sn] = comb

        for thr in Z_THRS:
            record_variant(
                f"(2) dualpath k={k_spec} z>={thr:.2f}",
                tag,
                {sn: dp_z_by_split[sn] >= thr for sn, _, _ in splits},
                splits,
                truth,
                registry,
            )

    # ------------------------------------------------------------------
    # (3) Negative anchors: score = z_pos - alpha * z_negmax
    #     z_negmax normalized by tuning scores against the negative anchors
    # ------------------------------------------------------------------
    b_pair_sim, b_prompt_sim = get_sims(BASE_WEIGHTS)
    neg_z_by_split: Dict[str, np.ndarray] = {}
    for sn, ti, hi in splits:
        n_neg = np.zeros((n_labels, hi.size), dtype=np.float64)
        for l_idx in range(n_labels):
            neg_g = ti[~truth[l_idx, ti]]
            neg_anc = select_diverse_anchors(
                neg_g,
                min(NEG_K, len(neg_g)),
                b_prompt_sim[l_idx],
                b_pair_sim,
            )
            t_neg_max = b_pair_sim[np.ix_(neg_anc, ti)].max(axis=0).astype(np.float64)
            h_neg_max = b_pair_sim[np.ix_(neg_anc, hi)].max(axis=0).astype(np.float64)
            mu = float(np.mean(t_neg_max))
            sd = max(float(np.std(t_neg_max)), EPS)
            n_neg[l_idx] = (h_neg_max - mu) / sd
        neg_z_by_split[sn] = n_neg

    for alpha in NEG_ALPHAS:
        for thr in Z_THRS:
            record_variant(
                f"(3) neganc a={alpha:.2f} z>={thr:.2f}",
                "[REALISTIC]",
                {
                    sn: (base_z_k10[sn] - alpha * neg_z_by_split[sn]) >= thr
                    for sn, _, _ in splits
                },
                splits,
                truth,
                registry,
            )

    # ------------------------------------------------------------------
    # (4) Supervised ceilings: LR, LinearSVC, cosine kNN, full centroid
    # ------------------------------------------------------------------
    sup_lr_c1_probs: Dict[str, np.ndarray] = {}

    for w in V1_WEIGHT_SETS:
        w_tag = f"{w[0]:.2f}/{w[1]:.2f}/{w[2]:.2f}"
        X_all = concat_weighted_embeddings(sender_vecs, subj_vecs, snippet_vecs, w)
        X_norm = l2_normalize_rows(X_all)
        p_sim, _ = get_sims(w)

        # LogisticRegression (all tuning labels)
        for C in LR_CS:
            probs_by_split: Dict[str, np.ndarray] = {}
            for sn, ti, hi in splits:
                hp = np.zeros((n_labels, hi.size), dtype=np.float64)
                for l_idx in range(n_labels):
                    y_tr = truth[l_idx, ti].astype(int)
                    clf = LogisticRegression(C=C, class_weight="balanced", max_iter=1000)
                    clf.fit(X_all[ti], y_tr)
                    hp[l_idx] = clf.predict_proba(X_all[hi])[:, 1]
                probs_by_split[sn] = hp
            if w == BASE_WEIGHTS and C == 1.0:
                sup_lr_c1_probs = probs_by_split
            for thr in PROB_THRS:
                record_variant(
                    f"(4) sup-LR({w_tag}) C={C} p>={thr:.1f}",
                    "[CEILING]",
                    {sn: probs_by_split[sn] >= thr for sn, _, _ in splits},
                    splits,
                    truth,
                    registry,
                )

        # LinearSVC (all tuning labels, z-normed on tuning decision scores)
        for C in SVC_CS:
            z_by_split = {}
            for sn, ti, hi in splits:
                hz = np.zeros((n_labels, hi.size), dtype=np.float64)
                for l_idx in range(n_labels):
                    y_tr = truth[l_idx, ti].astype(int)
                    clf = LinearSVC(C=C, class_weight="balanced", random_state=SEED, max_iter=2000)
                    clf.fit(X_all[ti], y_tr)
                    t_dec = clf.decision_function(X_all[ti])
                    h_dec = clf.decision_function(X_all[hi])
                    mu = float(np.mean(t_dec))
                    sd = max(float(np.std(t_dec)), EPS)
                    hz[l_idx] = (h_dec - mu) / sd
                z_by_split[sn] = hz
            for thr in SVC_THRS:
                record_variant(
                    f"(4) sup-SVC({w_tag}) C={C} z>={thr:.1f}",
                    "[CEILING]",
                    {sn: z_by_split[sn] >= thr for sn, _, _ in splits},
                    splits,
                    truth,
                    registry,
                )

        # kNN vote share
        for knn_k in KNN_KS:
            votes_by_split: Dict[str, np.ndarray] = {}
            for sn, ti, hi in splits:
                sim_ht = p_sim[np.ix_(hi, ti)]
                nn_local = np.argpartition(-sim_ht, knn_k - 1, axis=1)[:, :knn_k]
                nn_global = ti[nn_local]
                hv = np.zeros((n_labels, hi.size), dtype=np.float64)
                for l_idx in range(n_labels):
                    hv[l_idx] = truth[l_idx, nn_global].mean(axis=1)
                votes_by_split[sn] = hv
            if knn_k == 1:
                v_thrs = [0.5]
            elif knn_k == 3:
                v_thrs = [0.33, 0.67]
            else:
                v_thrs = [0.2, 0.4, 0.6, 0.8]
            for thr in v_thrs:
                record_variant(
                    f"(4) kNN({w_tag}) k={knn_k} v>={thr:.2f}",
                    "[CEILING]",
                    {sn: votes_by_split[sn] >= thr for sn, _, _ in splits},
                    splits,
                    truth,
                    registry,
                )

        # Full positive centroid cosine z
        cent_z_by_split: Dict[str, np.ndarray] = {}
        for sn, ti, hi in splits:
            hz = np.zeros((n_labels, hi.size), dtype=np.float64)
            for l_idx in range(n_labels):
                pos_g = ti[truth[l_idx, ti]]
                neg_g = ti[~truth[l_idx, ti]]
                cent = l2_normalize_vec(X_norm[pos_g].mean(axis=0))
                neg_sc = X_norm[neg_g] @ cent
                hold_sc = X_norm[hi] @ cent
                mu = float(np.mean(neg_sc))
                sd = max(float(np.std(neg_sc)), EPS)
                hz[l_idx] = (hold_sc - mu) / sd
            cent_z_by_split[sn] = hz
        for thr in CENTROID_Z_THRS:
            record_variant(
                f"(4) centroid({w_tag}) z>={thr:.2f}",
                "[CEILING]",
                {sn: cent_z_by_split[sn] >= thr for sn, _, _ in splits},
                splits,
                truth,
                registry,
            )

    # ------------------------------------------------------------------
    # (5) Ensembles
    # ------------------------------------------------------------------
    # 5a: average rank-normalized anchor-z (k=10) + supervised LR prob [CEILING]
    ens_scores: Dict[str, np.ndarray] = {}
    for sn, _, _ in splits:
        az = base_z_k10[sn]
        lp = sup_lr_c1_probs[sn]
        comb = np.zeros_like(az)
        for l_idx in range(n_labels):
            comb[l_idx] = 0.5 * rank_normalize_row(az[l_idx]) + 0.5 * rank_normalize_row(lp[l_idx])
        ens_scores[sn] = comb
    for thr in ENS_THRS:
        record_variant(
            f"(5) ens(rankAnc+rankSupLR) >={thr:.2f}",
            "[CEILING]",
            {sn: ens_scores[sn] >= thr for sn, _, _ in splits},
            splits,
            truth,
            registry,
        )

    # 5b: anchor-z (k=10) + Gmail promo flag bonus in z for promo label [REALISTIC]
    for bonus in FLAG_BONUSES:
        for thr in Z_THRS:
            preds_fb: Dict[str, np.ndarray] = {}
            for sn, _, hi in splits:
                z_mod = base_z_k10[sn].copy()
                z_mod[PROMO_FLAG_IDX] += bonus * is_promo_all[hi].astype(np.float64)
                preds_fb[sn] = z_mod >= thr
            record_variant(
                f"(5) anc+pflag_bonus={bonus:.1f} z>={thr:.2f}",
                "[REALISTIC]",
                preds_fb,
                splits,
                truth,
                registry,
            )

    # ------------------------------------------------------------------
    # Top 30 ranked by total FP + FN across BOTH splits
    # ------------------------------------------------------------------
    ranked = sorted(registry, key=lambda r: r["total_err"])
    print(f"\nEvaluated {len(ranked)} total configurations.")
    print("\n" + "=" * 124)
    print("TOP 30 CONFIGS RANKED BY TOTAL FP + FN (SUMMED ACROSS BOTH SPLITS)")
    print("=" * 124)
    print(
        f"{'#':>2s} {'type':11s} {'variant':42s} | {'sumErr':>6s} | "
        f"{'strP':>5s} {'strR':>5s} {'strFP':>5s} {'strFN':>5s} | "
        f"{'sdP':>5s} {'sdR':>5s} {'sdFP':>5s} {'sdFN':>5s}"
    )
    print("-" * 124)
    for rank, item in enumerate(ranked[:30], start=1):
        st = item["splits"]["stratified"]
        sd = item["splits"]["sender_disjoint"]
        print(
            f"{rank:2d} {item['tag']:11s} {item['name']:42s} | {item['total_err']:6d} | "
            f"{st['p']:5.3f} {st['r']:5.3f} {st['fp']:5d} {st['fn']:5d} | "
            f"{sd['p']:5.3f} {sd['r']:5.3f} {sd['fp']:5d} {sd['fn']:5d}"
        )

    elapsed = time.perf_counter() - t0
    print(f"\nTotal runtime: {elapsed:.2f}s")


if __name__ == "__main__":
    main()
