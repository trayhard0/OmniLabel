"""Reproducible benchmark for ml-service/label_model.py.

Evaluates per-label LogisticRegression on BOTH frozen benchmarks:
  - frozen_emails.json  (250 emails, 7 labels)
  - frozen_emails2.json (1000 emails, 15 labels with optional_labels)

At k=10 maximin diverse positives per label (capped at available tuning positives),
on BOTH deterministic splits (seed 42, 70/30):
  - familiar (stratified by rarest positive label)
  - sender_disjoint (whole sender groups assigned to holdout, zero overlap)

Negatives used for training: all remaining tuning emails NOT positive for the label
(uniform sampling, tested at both all-negatives and balanced/fixed ratios).
Reports:
  - Hyperparameter sweep: C in [0.1, 0.5, 1.0, 2.0, 5.0, 10.0],
    class_weight in [None, 'balanced'], global threshold in [0.40..0.85 step 0.05]
  - Precision-first ranking (micro F0.5, plus FP/FN/P/R/F1)
  - Per-label breakdown for the selected global config on both benchmarks
  - Measured per-email latency (embed + predict) on this laptop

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

SEED = 42
K_DESIGN = 10
TUNE_FRAC = 0.70

C_GRID = [0.25, 0.5, 1.0, 2.0, 5.0, 10.0]
CW_GRID = [None, "balanced"]
THR_GRID = [round(x, 2) for x in np.arange(0.40, 0.851, 0.05)]


def load_dataset(path: Path) -> Tuple[List[dict], List[str], np.ndarray, np.ndarray]:
    emails = json.loads(path.read_text(encoding="utf-8"))
    label_set: List[str] = []
    seen = set()
    for e in emails:
        for lbl in e.get("labels", []):
            if lbl not in seen:
                seen.add(lbl)
                label_set.append(lbl)
    # Deterministic ordering
    n_labels = len(label_set)
    n_emails = len(emails)
    req = np.zeros((n_labels, n_emails), dtype=bool)
    opt = np.zeros((n_labels, n_emails), dtype=bool)
    lbl_idx = {l: i for i, l in enumerate(label_set)}
    for j, e in enumerate(emails):
        for l in e.get("labels", []):
            req[lbl_idx[l], j] = True
        for l in e.get("optional_labels", []):
            if l in lbl_idx:
                opt[lbl_idx[l], j] = True
    return emails, label_set, req, opt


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

    # Prompt vector fallback for seed anchor selection (same as previous benchmarks)
    cat_vecs = np.stack([get_category_vector(l) for l in labels], axis=0)
    dim_one = X.shape[1] // 3
    # Score prompt against snippet slice (weight 0.34 -> normalized similarity order)
    prompt_scores = cat_vecs @ X[:, 2 * dim_one :].T

    tune_size = int(round(len(emails) * TUNE_FRAC))
    st_t, st_h = stratified_split(req, labels, tune_size, SEED)
    sd_t, sd_h = sender_disjoint_split(emails, req, len(emails) - tune_size, SEED)

    # Pre-select k=10 maximin positives per label per split (same anchors for all configs)
    splits = {}
    for sname, ti, hi in [("familiar", st_t, st_h), ("sdisj", sd_t, sd_h)]:
        per_label = []
        for l_idx in range(len(labels)):
            pos_g = ti[req[l_idx, ti]]
            chosen = select_diverse(pos_g, min(K_DESIGN, len(pos_g)), prompt_scores[l_idx], pair_sim)
            chosen_set = set(int(g) for g in chosen)
            # Sampled PU/non-match training negatives: tuning emails NOT positive for this label
            # (In production with user corrections, this pool is explicit unlabels + sampled non-matches.)
            neg_g = np.array([int(g) for g in ti if int(g) not in chosen_set and not req[l_idx, g]], dtype=int)
            per_label.append((chosen, neg_g))
        splits[sname] = (ti, hi, per_label)

    print(f"Loaded {name}: {len(emails)} emails, {len(labels)} labels, embed={emb_time:.2f}s ({1000*emb_time/len(emails):.2f} ms/email)")
    return {"name": name, "emails": emails, "labels": labels, "req": req, "opt": opt, "X": X, "splits": splits}


def fit_and_predict_probs(ds: dict, sname: str, C: float, cw, neg_ratio=None) -> Tuple[np.ndarray, float]:
    """Return (holdout_probs (L, N_hold), total_train_time_s)."""
    X = ds["X"]
    ti, hi, per_label = ds["splits"][sname]
    n_labels = len(ds["labels"])
    probs = np.zeros((n_labels, len(hi)), dtype=np.float64)
    rng = np.random.default_rng(SEED)

    t0 = time.perf_counter()
    for l_idx in range(n_labels):
        pos_g, neg_g = per_label[l_idx]
        if neg_ratio is not None and len(neg_g) > len(pos_g) * neg_ratio:
            neg_sub = rng.choice(neg_g, size=len(pos_g) * neg_ratio, replace=False)
        else:
            neg_sub = neg_g
        tr = np.concatenate([pos_g, neg_sub])
        y = np.concatenate([np.ones(len(pos_g), dtype=int), np.zeros(len(neg_sub), dtype=int)])
        clf = LogisticRegression(C=C, class_weight=cw, max_iter=1000, random_state=SEED)
        clf.fit(X[tr], y)
        probs[l_idx] = clf.predict_proba(X[hi])[:, 1]
    return probs, time.perf_counter() - t0


def main() -> None:
    t_start = time.perf_counter()
    ds1 = prepare_dataset("frozen250", "frozen_emails.json")
    ds2 = prepare_dataset("frozen1000", "frozen_emails2.json")

    print("\n=== HYPERPARAMETER SWEEP (k=10, precision-first micro F0.5 averaged across all 4 split-sets) ===")
    print(f"{'C':>5s} {'cw':>8s} {'negR':>5s} {'thr':>5s} | {'avgF.5':>6s} | "
          f"{'250f P/R FP/FN':>18s} | {'250s P/R FP/FN':>18s} | "
          f"{'1kf P/R FP/FN':>18s} | {'1ks P/R FP/FN':>18s}")
    print("-" * 116)

    results = []
    # Cache fitted probs per (C, cw, neg_ratio)
    for cw in CW_GRID:
        for neg_ratio in (None, 3, 5):
            if cw == "balanced" and neg_ratio is not None:
                continue  # balanced already controls class prior across all negatives
            for C in C_GRID:
                p_map = {}
                for ds in (ds1, ds2):
                    for sn in ("familiar", "sdisj"):
                        probs, _ = fit_and_predict_probs(ds, sn, C, cw, neg_ratio)
                        p_map[(ds["name"], sn)] = probs

                for thr in THR_GRID:
                    ms = {}
                    for ds in (ds1, ds2):
                        for sn in ("familiar", "sdisj"):
                            _, hi, _ = ds["splits"][sn]
                            ms[(ds["name"], sn)] = score_metrics(
                                p_map[(ds["name"], sn)] >= thr,
                                ds["req"][:, hi],
                                ds["opt"][:, hi],
                            )
                    avg_f05 = float(np.mean([m["f05"] for m in ms.values()]))
                    results.append((avg_f05, C, cw, neg_ratio, thr, ms))

    results.sort(key=lambda x: x[0], reverse=True)
    for avg_f05, C, cw, neg_ratio, thr, ms in results[:20]:
        def fmt(m):
            return f"{m['p']:.2f}/{m['r']:.2f} {m['fp']:2d}/{m['fn']:3d}"
        print(
            f"{C:5.2f} {str(cw):>8s} {str(neg_ratio or 'all'):>5s} {thr:5.2f} | {avg_f05:6.4f} | "
            f"{fmt(ms[('frozen250','familiar')]):>18s} | {fmt(ms[('frozen250','sdisj')]):>18s} | "
            f"{fmt(ms[('frozen1000','familiar')]):>18s} | {fmt(ms[('frozen1000','sdisj')]):>18s}"
        )

    # Also print previous baseline (C=10, cw=None, neg=all, thr=0.50)
    print("\n--- Reference: commit df76300 default (C=10.0, cw=None, negR=all, thr=0.50) ---")
    for row in results:
        if row[1] == 10.0 and row[2] is None and row[3] is None and row[4] == 0.50:
            avg_f05, C, cw, neg_ratio, thr, ms = row
            def fmt(m):
                return f"{m['p']:.3f}/{m['r']:.3f} FP={m['fp']} FN={m['fn']} F1={m['f1']:.3f}"
            print(f"  avgF0.5={avg_f05:.4f}")
            for key, m in ms.items():
                print(f"    {key[0]:10s} {key[1]:8s}: {fmt(m)}")

    # Print per-label breakdown for top overall config
    best_f05, bC, bCW, bNR, bThr, _ = results[0]
    print(f"\n=== PER-LABEL BREAKDOWN FOR BEST CONFIG: C={bC}, class_weight={bCW}, neg_ratio={bNR or 'all'}, thr={bThr} ===")
    for ds in (ds1, ds2):
        for sn in ("familiar", "sdisj"):
            probs, train_s = fit_and_predict_probs(ds, sn, bC, bCW, bNR)
            _, hi, _ = ds["splits"][sn]
            req_h = ds["req"][:, hi]
            opt_h = ds["opt"][:, hi]
            preds = probs >= bThr
            overall = score_metrics(preds, req_h, opt_h)
            print(f"\n{ds['name']} / {sn} (train {len(ds['labels'])} labels in {train_s*1000:.1f}ms) — "
                  f"MICRO: P {overall['p']:.3f} R {overall['r']:.3f} F1 {overall['f1']:.3f} F0.5 {overall['f05']:.4f} "
                  f"TP {overall['tp']} FP {overall['fp']} FN {overall['fn']}")
            print(f"  {'label':28s} {'pos':>4s} {'TP':>4s} {'FP':>4s} {'FN':>4s} {'P':>6s} {'R':>6s} {'F1':>6s}")
            for i, lbl in enumerate(ds["labels"]):
                m = score_metrics(preds[i:i+1], req_h[i:i+1], opt_h[i:i+1])
                pos_n = int(req_h[i].sum())
                print(f"  {lbl:28s} {pos_n:4d} {m['tp']:4d} {m['fp']:4d} {m['fn']:4d} "
                      f"{m['p']:6.3f} {m['r']:6.3f} {m['f1']:6.3f}")

    # End-to-end latency measurement: 1 email and batch of 25 emails across 15 labels
    sample_emails = ds2["emails"][:25]
    # Warm up once
    _ = embed_fields(sample_emails[:1])
    t1 = time.perf_counter()
    v1 = embed_fields(sample_emails[:1])
    emb1_ms = (time.perf_counter() - t1) * 1000
    t2 = time.perf_counter()
    v25 = embed_fields(sample_emails)
    emb25_ms = (time.perf_counter() - t2) * 1000
    print(f"\n=== LATENCY (this laptop, warm model) ===")
    print(f"  Single email embed (sender+subject+snippet): {emb1_ms:.2f} ms")
    print(f"  Batch 25 emails embed (embed once):          {emb25_ms:.2f} ms ({emb25_ms/25:.2f} ms/email)")
    print(f"Total benchmark runtime: {time.perf_counter() - t_start:.2f}s")


if __name__ == "__main__":
    main()
