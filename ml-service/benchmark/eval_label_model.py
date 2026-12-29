"""Reproducible benchmark for ml-service/label_model.py.

Evaluates per-label LogisticRegression on BOTH frozen benchmarks:
  - frozen_emails.json  (250 emails, 7 labels)
  - frozen_emails2.json (1000 emails, 15 labels with optional_labels)

Two clearly separated evaluation modes (70/30 deterministic splits, seed 42):
  1. PRODUCTION-REALISTIC [HEADLINE]:
     - Random k=10 positives per label (capped at available) over 10 seeds (0..9).
     - Negatives sampled EXACTLY like LabelSyncService.retrainLabel:
         max(20, 5 * len(pos)) sampled randomly from the tuning pool excluding
         ONLY the chosen positives (NO ground-truth exclusion; unlabeled true
         positives can pollute the negative sample, matching production).
     - Reports mean and min..max range across the 10 seeds.
  2. CEILING [REFERENCE ONLY]:
     - Maximin diverse k=10 positives per label.
     - ALL tuning emails not ground-truth positive for the label as clean negatives.

Selection protocol (no sender-disjoint leakage):
  - Candidate (C, class_weight, global threshold) is selected using FAMILIAR
    splits only (mean micro F0.5 on frozen250/familiar + frozen1000/familiar)
    under the production-realistic protocol.
  - Sender-disjoint splits are reported untouched for generalization.
  - Includes threshold sensitivity sweep [0.40, 0.45, 0.50, 0.55] on all 4 splits.
  - Includes per-label TP/FP/FN/P/R for the SELECTED config on all 4 splits
    (both realistic and ceiling).

Optional labels (frozen_emails2.json):
  - Tagging an optional label is NOT a false positive.
  - Missing an optional label is NOT a false negative.

Run from ml-service/:
    python benchmark/eval_label_model.py
"""

import json
import sys
import time
from pathlib import Path
from typing import Dict, List, Set, Tuple

import numpy as np
from sklearn.linear_model import LogisticRegression

BENCH_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH_DIR.parent))

from classifier import get_category_vector  # noqa: E402
from label_model import embed_fields  # noqa: E402

SPLIT_SEED = 42
REALISTIC_SEEDS = list(range(10))  # 10 random seeds
K_DESIGN = 10
TUNE_FRAC = 0.70
MIN_SAMPLED_NEG = 20
NEG_PER_POS = 5

C_GRID = [0.5, 1.0, 2.0, 5.0, 10.0]
CW_GRID = ["balanced", None]
THR_GRID = [0.40, 0.45, 0.50, 0.55, 0.60]
SENS_THRS = [0.40, 0.45, 0.50, 0.55]


def load_dataset(path: Path) -> Tuple[List[dict], List[str], np.ndarray, np.ndarray]:
    emails = json.loads(path.read_text(encoding="utf-8"))
    labels: List[str] = []
    seen: Set[str] = set()
    for e in emails:
        for lbl in e.get("labels", []):
            if lbl not in seen:
                seen.add(lbl)
                labels.append(lbl)
    n_labels = len(labels)
    n_emails = len(emails)
    req = np.zeros((n_labels, n_emails), dtype=bool)
    opt = np.zeros((n_labels, n_emails), dtype=bool)
    lbl_idx = {l: i for i, l in enumerate(labels)}
    for j, e in enumerate(emails):
        for l in e.get("labels", []):
            req[lbl_idx[l], j] = True
        for l in e.get("optional_labels", []):
            if l in lbl_idx:
                opt[lbl_idx[l], j] = True
    return emails, labels, req, opt


def stratified_split(req: np.ndarray, labels: List[str], tune_size: int, seed: int) -> Tuple[np.ndarray, np.ndarray]:
    _, n_emails = req.shape
    label_counts = req.sum(axis=1)
    strata: Dict[str, List[int]] = {}
    for idx in range(n_emails):
        pos = np.flatnonzero(req[:, idx])
        key = "__none__" if pos.size == 0 else labels[int(pos[np.argmin(label_counts[pos])])]
        strata.setdefault(key, []).append(idx)

    rng = np.random.default_rng(seed)
    tune_ratio = tune_size / n_emails
    t_b: List[List[int]] = []
    h_b: List[List[int]] = []
    for key in sorted(strata.keys()):
        bucket = list(strata[key])
        rng.shuffle(bucket)
        nt = int(round(len(bucket) * tune_ratio))
        t_b.append(bucket[:nt])
        h_b.append(bucket[nt:])
    cur = sum(len(b) for b in t_b)
    while cur < tune_size:
        largest = max(range(len(h_b)), key=lambda i: len(h_b[i]))
        t_b[largest].append(h_b[largest].pop())
        cur += 1
    while cur > tune_size:
        largest = max(range(len(t_b)), key=lambda i: len(t_b[i]))
        h_b[largest].append(t_b[largest].pop())
        cur -= 1
    return (
        np.sort(np.array([i for b in t_b for i in b], dtype=int)),
        np.sort(np.array([i for b in h_b for i in b], dtype=int)),
    )


def sender_disjoint_split(emails: List[dict], req: np.ndarray, hold_target: int, seed: int) -> Tuple[np.ndarray, np.ndarray]:
    groups: Dict[str, List[int]] = {}
    for idx, e in enumerate(emails):
        groups.setdefault((e.get("sender") or "").strip(), []).append(idx)
    keys = sorted(groups.keys())
    rng = np.random.default_rng(seed)
    rng.shuffle(keys)

    total_pos = req.sum(axis=1)
    hold_pos = np.zeros(req.shape[0], dtype=int)
    hold_set: Set[str] = set()
    hold_count = 0

    def ok(k: str) -> bool:
        grp_pos = req[:, groups[k]].sum(axis=1)
        return bool(np.all(total_pos - (hold_pos + grp_pos) >= 1))

    for k in keys:
        if np.all(hold_pos >= 1):
            break
        grp_pos = req[:, groups[k]].sum(axis=1)
        if np.any((hold_pos == 0) & (grp_pos > 0)) and ok(k):
            hold_set.add(k)
            hold_pos += grp_pos
            hold_count += len(groups[k])

    for k in keys:
        if k in hold_set or hold_count >= hold_target:
            continue
        if not ok(k):
            continue
        n_g = len(groups[k])
        if abs((hold_count + n_g) - hold_target) > abs(hold_count - hold_target):
            continue
        hold_set.add(k)
        hold_pos += req[:, groups[k]].sum(axis=1)
        hold_count += n_g

    t_idx = np.sort(np.array([i for k in keys if k not in hold_set for i in groups[k]], dtype=int))
    h_idx = np.sort(np.array([i for k in keys if k in hold_set for i in groups[k]], dtype=int))
    return t_idx, h_idx


def select_diverse(pos_indices: np.ndarray, k: int, prompt_scores: np.ndarray, pair_sim: np.ndarray) -> np.ndarray:
    if pos_indices.size <= k:
        return pos_indices.copy()
    seed_pos = int(pos_indices[int(np.argmax(prompt_scores[pos_indices]))])
    chosen = [seed_pos]
    remaining = [int(i) for i in pos_indices if int(i) != seed_pos]
    while len(chosen) < k and remaining:
        max_to_chosen = pair_sim[np.ix_(remaining, chosen)].max(axis=1)
        chosen.append(remaining.pop(int(np.argmin(max_to_chosen))))
    return np.array(chosen, dtype=int)


def score_metrics(preds: np.ndarray, req: np.ndarray, opt: np.ndarray) -> Dict[str, float]:
    """Optional labels are neutral: neither FP nor FN."""
    tp = int(np.count_nonzero(preds & req))
    fp = int(np.count_nonzero(preds & (~req) & (~opt)))
    fn = int(np.count_nonzero((~preds) & req))
    p = tp / (tp + fp) if (tp + fp) else 0.0
    r = tp / (tp + fn) if (tp + fn) else 0.0
    f1 = (2 * p * r / (p + r)) if (p + r) else 0.0
    f05 = (1.25 * p * r / (0.25 * p + r)) if (0.25 * p + r) else 0.0
    return {"tp": tp, "fp": fp, "fn": fn, "p": p, "r": r, "f1": f1, "f05": f05}


def prepare_dataset(name: str, filename: str) -> dict:
    emails, labels, req, opt = load_dataset(BENCH_DIR / filename)
    t0 = time.perf_counter()
    X = embed_fields(emails)
    emb_time = time.perf_counter() - t0
    pair_sim = X @ X.T

    cat_vecs = np.stack([get_category_vector(l) for l in labels], axis=0)
    dim_one = X.shape[1] // 3
    prompt_scores = cat_vecs @ X[:, 2 * dim_one :].T

    tune_size = int(round(len(emails) * TUNE_FRAC))
    st_t, st_h = stratified_split(req, labels, tune_size, SPLIT_SEED)
    sd_t, sd_h = sender_disjoint_split(emails, req, len(emails) - tune_size, SPLIT_SEED)

    splits: Dict[str, dict] = {}
    for sname, ti, hi in [("familiar", st_t, st_h), ("sdisj", sd_t, sd_h)]:
        # Ceiling: maximin k=10 + ALL clean ground-truth negatives
        ceiling_sets = []
        for l_idx in range(len(labels)):
            pos_g = ti[req[l_idx, ti]]
            chosen = select_diverse(pos_g, min(K_DESIGN, len(pos_g)), prompt_scores[l_idx], pair_sim)
            chosen_set = set(int(g) for g in chosen)
            neg_g = np.array([int(g) for g in ti if int(g) not in chosen_set and not req[l_idx, g]], dtype=int)
            ceiling_sets.append((chosen, neg_g))

        # Production-realistic: 10 random seeds, random k=10 positives,
        # max(20, 5*pos) negatives sampled from tuning pool excluding ONLY chosen positives
        # (NO ground-truth exclusion — unlabeled true positives pollute negatives).
        realistic_by_seed = []
        for s in REALISTIC_SEEDS:
            rng = np.random.default_rng(1000 + s)
            per_label = []
            for l_idx in range(len(labels)):
                pos_pool = ti[req[l_idx, ti]]
                k_take = min(K_DESIGN, len(pos_pool))
                chosen = rng.choice(pos_pool, size=k_take, replace=False)
                chosen_set = set(int(g) for g in chosen)
                unl_pool = np.array([int(g) for g in ti if int(g) not in chosen_set], dtype=int)
                n_neg = min(len(unl_pool), max(MIN_SAMPLED_NEG, k_take * NEG_PER_POS))
                neg_sample = rng.choice(unl_pool, size=n_neg, replace=False)
                per_label.append((chosen, neg_sample))
            realistic_by_seed.append(per_label)

        splits[sname] = {
            "ti": ti,
            "hi": hi,
            "ceiling": ceiling_sets,
            "realistic": realistic_by_seed,
        }

    print(
        f"Loaded {name}: {len(emails)} emails, {len(labels)} labels, "
        f"embed={emb_time:.2f}s ({1000 * emb_time / len(emails):.2f} ms/email)"
    )
    return {
        "name": name,
        "emails": emails,
        "labels": labels,
        "req": req,
        "opt": opt,
        "X": X,
        "splits": splits,
    }


def fit_probs(X: np.ndarray, hi: np.ndarray, per_label: List[Tuple[np.ndarray, np.ndarray]], C: float, cw) -> np.ndarray:
    probs = np.zeros((len(per_label), len(hi)), dtype=np.float64)
    for l_idx, (pos_g, neg_g) in enumerate(per_label):
        tr = np.concatenate([pos_g, neg_g])
        y = np.concatenate([np.ones(len(pos_g), dtype=int), np.zeros(len(neg_g), dtype=int)])
        clf = LogisticRegression(C=C, class_weight=cw, max_iter=1000, random_state=SPLIT_SEED)
        clf.fit(X[tr], y)
        probs[l_idx] = clf.predict_proba(X[hi])[:, 1]
    return probs


def summarize_realistic_metrics(probs_list: List[np.ndarray], req_h: np.ndarray, opt_h: np.ndarray, thr: float) -> dict:
    ms = [score_metrics(p >= thr, req_h, opt_h) for p in probs_list]
    def stats(key: str) -> Tuple[float, float, float]:
        vals = [m[key] for m in ms]
        return float(np.mean(vals)), float(np.min(vals)), float(np.max(vals))
    return {
        "f05": stats("f05"),
        "f1": stats("f1"),
        "p": stats("p"),
        "r": stats("r"),
        "fp": stats("fp"),
        "fn": stats("fn"),
        "tp": stats("tp"),
        "raw": ms,
    }


def print_per_label_realistic(
    title: str,
    labels: List[str],
    probs_list: List[np.ndarray],
    req_h: np.ndarray,
    opt_h: np.ndarray,
    thr: float,
) -> None:
    overall = summarize_realistic_metrics(probs_list, req_h, opt_h, thr)
    print(
        f"\n{title} (10-seed mean [min..max]) — "
        f"P {overall['p'][0]:.3f} R {overall['r'][0]:.3f} F1 {overall['f1'][0]:.3f} "
        f"F0.5 {overall['f05'][0]:.4f} [{overall['f05'][1]:.4f}..{overall['f05'][2]:.4f}] "
        f"FP {overall['fp'][0]:.1f} [{overall['fp'][1]:.0f}..{overall['fp'][2]:.0f}] "
        f"FN {overall['fn'][0]:.1f} [{overall['fn'][1]:.0f}..{overall['fn'][2]:.0f}]"
    )
    print(f"  {'label':28s} {'pos':>4s} {'avgTP':>6s} {'avgFP':>6s} {'avgFN':>6s} {'avgP':>6s} {'avgR':>6s}")
    for i, lbl in enumerate(labels):
        ms = [score_metrics((p >= thr)[i : i + 1], req_h[i : i + 1], opt_h[i : i + 1]) for p in probs_list]
        pos_n = int(req_h[i].sum())
        print(
            f"  {lbl:28s} {pos_n:4d} "
            f"{np.mean([m['tp'] for m in ms]):6.1f} "
            f"{np.mean([m['fp'] for m in ms]):6.1f} "
            f"{np.mean([m['fn'] for m in ms]):6.1f} "
            f"{np.mean([m['p'] for m in ms]):6.3f} "
            f"{np.mean([m['r'] for m in ms]):6.3f}"
        )


def print_per_label_ceiling(
    title: str,
    labels: List[str],
    probs: np.ndarray,
    req_h: np.ndarray,
    opt_h: np.ndarray,
    thr: float,
) -> None:
    preds = probs >= thr
    overall = score_metrics(preds, req_h, opt_h)
    print(
        f"\n{title} — "
        f"P {overall['p']:.3f} R {overall['r']:.3f} F1 {overall['f1']:.3f} "
        f"F0.5 {overall['f05']:.4f} TP {overall['tp']} FP {overall['fp']} FN {overall['fn']}"
    )
    print(f"  {'label':28s} {'pos':>4s} {'TP':>4s} {'FP':>4s} {'FN':>4s} {'P':>6s} {'R':>6s}")
    for i, lbl in enumerate(labels):
        m = score_metrics(preds[i : i + 1], req_h[i : i + 1], opt_h[i : i + 1])
        print(
            f"  {lbl:28s} {int(req_h[i].sum()):4d} {m['tp']:4d} {m['fp']:4d} {m['fn']:4d} "
            f"{m['p']:6.3f} {m['r']:6.3f}"
        )


def main() -> None:
    t0 = time.perf_counter()
    ds1 = prepare_dataset("frozen250", "frozen_emails.json")
    ds2 = prepare_dataset("frozen1000", "frozen_emails2.json")

    # 1. Select (C, class_weight, thr) on FAMILIAR splits ONLY under production-realistic protocol
    print("\n=== STEP 1: SELECTION ON FAMILIAR SPLITS ONLY (PRODUCTION-REALISTIC, 10 SEEDS) ===")
    print(
        f"{'C':>5s} {'cw':>8s} {'thr':>5s} | {'famF.5':>6s} | "
        f"{'250f P/R FP/FN':>19s} | {'1kf P/R FP/FN':>19s}"
    )
    print("-" * 74)

    cache_real: Dict[Tuple[float, object, str, str], List[np.ndarray]] = {}
    candidates = []
    for cw in CW_GRID:
        for C in C_GRID:
            for ds in (ds1, ds2):
                sp = ds["splits"]["familiar"]
                probs_list = [fit_probs(ds["X"], sp["hi"], s_set, C, cw) for s_set in sp["realistic"]]
                cache_real[(C, cw, ds["name"], "familiar")] = probs_list

            for thr in THR_GRID:
                m250 = summarize_realistic_metrics(
                    cache_real[(C, cw, "frozen250", "familiar")],
                    ds1["req"][:, ds1["splits"]["familiar"]["hi"]],
                    ds1["opt"][:, ds1["splits"]["familiar"]["hi"]],
                    thr,
                )
                m1k = summarize_realistic_metrics(
                    cache_real[(C, cw, "frozen1000", "familiar")],
                    ds2["req"][:, ds2["splits"]["familiar"]["hi"]],
                    ds2["opt"][:, ds2["splits"]["familiar"]["hi"]],
                    thr,
                )
                fam_f05 = 0.5 * (m250["f05"][0] + m1k["f05"][0])
                candidates.append((fam_f05, C, cw, thr, m250, m1k))

    candidates.sort(key=lambda r: r[0], reverse=True)
    for fam_f05, C, cw, thr, m250, m1k in candidates[:12]:
        print(
            f"{C:5.1f} {str(cw):>8s} {thr:5.2f} | {fam_f05:6.4f} | "
            f"{m250['p'][0]:.2f}/{m250['r'][0]:.2f} {m250['fp'][0]:4.1f}/{m250['fn'][0]:4.1f} | "
            f"{m1k['p'][0]:.2f}/{m1k['r'][0]:.2f} {m1k['fp'][0]:4.1f}/{m1k['fn'][0]:4.1f}"
        )

    sel_f05, sel_C, sel_cw, sel_thr, _, _ = candidates[0]
    print(
        f"\nSELECTED (familiar-only, production-realistic): "
        f"C={sel_C}, class_weight={sel_cw}, thr={sel_thr} (familiar avg F0.5={sel_f05:.4f})"
    )

    # Fit sender-disjoint realistic & all 4 ceiling splits ONLY for the selected (C, cw)
    for ds in (ds1, ds2):
        sp_sd = ds["splits"]["sdisj"]
        cache_real[(sel_C, sel_cw, ds["name"], "sdisj")] = [
            fit_probs(ds["X"], sp_sd["hi"], s_set, sel_C, sel_cw) for s_set in sp_sd["realistic"]
        ]

    cache_ceil: Dict[Tuple[str, str], np.ndarray] = {}
    for ds in (ds1, ds2):
        for sn in ("familiar", "sdisj"):
            sp = ds["splits"][sn]
            cache_ceil[(ds["name"], sn)] = fit_probs(ds["X"], sp["hi"], sp["ceiling"], sel_C, sel_cw)

    # 2. Threshold sensitivity table across ALL 4 splits (selected C, cw)
    print(f"\n=== STEP 2: THRESHOLD SENSITIVITY (C={sel_C}, cw={sel_cw}) ===")
    print("PRODUCTION-REALISTIC (10-seed mean):")
    print(f"  {'thr':>5s} | {'250f F.5 (FP/FN)':>18s} | {'250s F.5 (FP/FN)':>18s} | {'1kf F.5 (FP/FN)':>18s} | {'1ks F.5 (FP/FN)':>18s}")
    for thr in SENS_THRS:
        cols = []
        for ds in (ds1, ds2):
            for sn in ("familiar", "sdisj"):
                hi = ds["splits"][sn]["hi"]
                m = summarize_realistic_metrics(
                    cache_real[(sel_C, sel_cw, ds["name"], sn)],
                    ds["req"][:, hi],
                    ds["opt"][:, hi],
                    thr,
                )
                cols.append(f"{m['f05'][0]:.3f} ({m['fp'][0]:4.1f}/{m['fn'][0]:5.1f})")
        print(f"  {thr:5.2f} | " + " | ".join(f"{c:>18s}" for c in cols))

    print("\nCEILING (maximin k=10 + all clean negatives):")
    print(f"  {'thr':>5s} | {'250f F.5 (FP/FN)':>18s} | {'250s F.5 (FP/FN)':>18s} | {'1kf F.5 (FP/FN)':>18s} | {'1ks F.5 (FP/FN)':>18s}")
    for thr in SENS_THRS:
        cols = []
        for ds in (ds1, ds2):
            for sn in ("familiar", "sdisj"):
                hi = ds["splits"][sn]["hi"]
                m = score_metrics(
                    cache_ceil[(ds["name"], sn)] >= thr,
                    ds["req"][:, hi],
                    ds["opt"][:, hi],
                )
                cols.append(f"{m['f05']:.3f} ({m['fp']:4d}/{m['fn']:5d})")
        print(f"  {thr:5.2f} | " + " | ".join(f"{c:>18s}" for c in cols))

    # 3. Full per-label breakdown for SELECTED config on ALL 4 splits (REALISTIC + CEILING)
    print(f"\n=== STEP 3A: PER-LABEL PRODUCTION-REALISTIC (C={sel_C}, cw={sel_cw}, thr={sel_thr}) ===")
    for ds in (ds1, ds2):
        for sn in ("familiar", "sdisj"):
            hi = ds["splits"][sn]["hi"]
            print_per_label_realistic(
                f"{ds['name']} / {sn} [REALISTIC]",
                ds["labels"],
                cache_real[(sel_C, sel_cw, ds["name"], sn)],
                ds["req"][:, hi],
                ds["opt"][:, hi],
                sel_thr,
            )

    print(f"\n=== STEP 3B: PER-LABEL CEILING (C={sel_C}, cw={sel_cw}, thr={sel_thr}) ===")
    for ds in (ds1, ds2):
        for sn in ("familiar", "sdisj"):
            hi = ds["splits"][sn]["hi"]
            print_per_label_ceiling(
                f"{ds['name']} / {sn} [CEILING]",
                ds["labels"],
                cache_ceil[(ds["name"], sn)],
                ds["req"][:, hi],
                ds["opt"][:, hi],
                sel_thr,
            )

    # Also print previous config (C=5.0, balanced, thr=0.45) realistic summary for direct comparison
    print("\n=== COMPARISON: PREVIOUS CONFIG (C=5.0, balanced, thr=0.45) [REALISTIC] ===")
    for ds in (ds1, ds2):
        for sn in ("familiar", "sdisj"):
            key = (5.0, "balanced", ds["name"], sn)
            if key not in cache_real:
                sp = ds["splits"][sn]
                cache_real[key] = [fit_probs(ds["X"], sp["hi"], s_set, 5.0, "balanced") for s_set in sp["realistic"]]
            hi = ds["splits"][sn]["hi"]
            m = summarize_realistic_metrics(cache_real[key], ds["req"][:, hi], ds["opt"][:, hi], 0.45)
            print(
                f"  {ds['name']:10s} / {sn:8s}: P {m['p'][0]:.3f} R {m['r'][0]:.3f} "
                f"F1 {m['f1'][0]:.3f} F0.5 {m['f05'][0]:.4f} [{m['f05'][1]:.4f}..{m['f05'][2]:.4f}] "
                f"FP {m['fp'][0]:.1f} [{m['fp'][1]:.0f}..{m['fp'][2]:.0f}] "
                f"FN {m['fn'][0]:.1f} [{m['fn'][1]:.0f}..{m['fn'][2]:.0f}]"
            )

    print(f"\nTotal benchmark runtime: {time.perf_counter() - t0:.2f}s")


if __name__ == "__main__":
    main()
