"""Active-learning verification for OmniLabel.

Evaluates active-learning strategies on BOTH frozen_emails.json (250/7) and
frozen_emails2.json (1000/15, optional_labels neutral), strictly using:
  - Current landed stack (all-MiniLM-L6-v2, field weights 0.25/0.50/0.25,
    hashed word 1-2grams w=0.5, cleaner negatives: sample 200, pos_cut=0.45,
    oth_cut=0.75, C=8.0, class_weight="balanced").
  - Deterministic 70/30 splits (SPLIT_SEED=42): familiar + untouched sender-disjoint.
  - 10 random seeds (0..9).
  - Familiar-only threshold selection (sdisj reported untouched).
  - Explicit user rejections ("No" answers) are NEVER filtered by cleaner negatives.
  - Optional labels: answering a question on an optional label is treated as "Yes"
    (consistent with benchmark neutrality — neither FP nor FN if tagged/missed).

Experiments:
  1. k=5 random start: borderline vs top vs mix (3 borderline + 2 top) at 0, 10, 40 answers.
  2. k=3 and k=10 random start: borderline vs top vs mix at 0, 10, 40 answers.
  3. k=5 clustered near-duplicate start (1 seed + 4 closest positive neighbors):
     borderline vs top vs mix at 0, 10, 40 answers.
  4. k=5 imperfect answers (90% correct, 10% flipped): borderline vs top vs mix at 0, 10, 40.
  5. Threshold sweep [0.30, 0.35, 0.40, 0.45, 0.50, 0.55] at 0, 10, 40 answers (familiar-selected).
  6. Per-label breakdown for k=5 random start: 0 vs 10 borderline vs 40 borderline (all 4 splits).

Run from ml-service/:
    python -u benchmark/eval_active_learning.py
"""

import sys
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import numpy as np
from scipy import sparse
from sklearn.linear_model import LogisticRegression

BENCH_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH_DIR.parent))
sys.path.insert(0, str(BENCH_DIR))

import config  # noqa: E402
import label_model  # noqa: E402
from eval_label_model import (  # noqa: E402
    REALISTIC_SEEDS,
    SPLIT_SEED,
    TUNE_FRAC,
    load_dataset,
    score_metrics,
    sender_disjoint_split,
    stratified_split,
)

# Round schedule: batches of [5, 5, 10, 10, 10] -> cumulative answers [0, 5, 10, 20, 30, 40]
ROUND_BATCHES = [5, 5, 10, 10, 10]
CHECKPOINTS = (0, 10, 40)
THR_SWEEP = [0.30, 0.35, 0.40, 0.45, 0.50, 0.55]
BASE_THR = config.LABEL_MODEL_THRESHOLD  # 0.45
POS_CUT = config.LABEL_MODEL_NEG_POS_COSINE_CUTOFF  # 0.45
OTH_CUT = config.LABEL_MODEL_OTHER_LABEL_COSINE_CUTOFF  # 0.75
NEG_N = config.LABEL_MODEL_SAMPLED_NEG_TARGET  # 200
C_VAL = config.LABEL_MODEL_C  # 8.0


def prepare_ds(name: str, filename: str) -> dict:
    emails, labels, req, opt = load_dataset(BENCH_DIR / filename)
    t0 = time.perf_counter()
    dense = label_model.embed_dense_fields(emails)
    word = label_model.build_word_matrix(emails)
    feat = sparse.hstack([sparse.csr_matrix(dense), word]).tocsr()
    sim = dense @ dense.T
    tune_size = int(round(len(emails) * TUNE_FRAC))
    st_t, st_h = stratified_split(req, labels, tune_size, SPLIT_SEED)
    sd_t, sd_h = sender_disjoint_split(emails, req, len(emails) - tune_size, SPLIT_SEED)
    print(f"[r2] Prepared {name}: {len(emails)} emails, {len(labels)} labels, dim={feat.shape[1]} ({time.perf_counter()-t0:.2f}s)", flush=True)
    return {
        "name": name,
        "emails": emails,
        "labels": labels,
        "req": req,
        "opt": opt,
        "dense": dense,
        "feat": feat,
        "sim": sim,
        "splits": {
            "familiar": {"ti": st_t, "hi": st_h},
            "sdisj": {"ti": sd_t, "hi": sd_h},
        },
    }


def init_seed_positions(
    ds: dict,
    ti: np.ndarray,
    k: int,
    clustered: bool,
    seed: int,
) -> Tuple[List[List[int]], List[List[int]]]:
    """Return initial chosen positives and sampled negative candidates (size 200) per label."""
    rng = np.random.default_rng(1000 + seed)
    req = ds["req"]
    sim = ds["sim"]
    n_labels = len(ds["labels"])
    pos_lists: List[List[int]] = []
    smp_lists: List[List[int]] = []

    for l_idx in range(n_labels):
        pos_pool = ti[req[l_idx, ti]]
        k_take = min(k, len(pos_pool))
        if clustered and k_take > 1 and len(pos_pool) > k_take:
            anchor = int(rng.choice(pos_pool))
            others = np.array([int(i) for i in pos_pool if int(i) != anchor], dtype=int)
            # Pick nearest neighbors to simulate near-duplicate/same-sender start
            order = np.argsort(-sim[others, anchor])
            chosen = [anchor] + [int(others[i]) for i in order[: k_take - 1]]
        else:
            chosen = [int(i) for i in rng.choice(pos_pool, size=k_take, replace=False)]

        chosen_set = set(chosen)
        unl_pool = np.array([int(g) for g in ti if int(g) not in chosen_set], dtype=int)
        n_neg = min(len(unl_pool), NEG_N)
        neg_cands = [int(i) for i in rng.choice(unl_pool, size=n_neg, replace=False)]
        pos_lists.append(chosen)
        smp_lists.append(neg_cands)

    return pos_lists, smp_lists


def fit_and_score(
    feat: sparse.csr_matrix,
    sim: np.ndarray,
    pos_ids: List[int],
    exp_neg_ids: List[int],
    smp_cands: List[int],
    other_ex_ids: List[int],
    eval_idx: np.ndarray,
    pool_idx: np.ndarray,
) -> Tuple[np.ndarray, np.ndarray]:
    """Fit balanced LR with cleaner negatives (explicit rejections NEVER filtered)."""
    pos_set = set(pos_ids)
    exp_set = set(exp_neg_ids)

    # 1. Explicit negatives: NEVER filtered
    neg_list = [g for g in exp_neg_ids if g not in pos_set]
    neg_set = set(neg_list)

    # 2. Sampled negatives: drop max cosine > POS_CUT to any positive
    smp_arr = np.array([g for g in smp_cands if g not in pos_set and g not in neg_set], dtype=int)
    if smp_arr.size > 0:
        max_sim = sim[np.ix_(smp_arr, pos_ids)].max(axis=1)
        kept = smp_arr[max_sim <= POS_CUT]
        if kept.size == 0 and not neg_list:
            order = np.argsort(max_sim)
            kept = smp_arr[order[: max(1, min(10, smp_arr.size))]]
        for g in kept:
            gi = int(g)
            neg_list.append(gi)
            neg_set.add(gi)

    # 3. Other labels' examples: keep max cosine <= OTH_CUT
    oth_arr = np.array([g for g in other_ex_ids if g not in pos_set and g not in neg_set and g not in exp_set], dtype=int)
    if oth_arr.size > 0:
        max_sim_o = sim[np.ix_(oth_arr, pos_ids)].max(axis=1)
        kept_o = oth_arr[max_sim_o <= OTH_CUT]
        for g in kept_o:
            gi = int(g)
            neg_list.append(gi)
            neg_set.add(gi)

    pos_arr = np.array(pos_ids, dtype=int)
    neg_arr = np.array(neg_list, dtype=int)
    tr = np.concatenate([pos_arr, neg_arr])
    y = np.concatenate([np.ones(len(pos_arr), dtype=int), np.zeros(len(neg_arr), dtype=int)])

    clf = LogisticRegression(
        C=C_VAL,
        class_weight="balanced",
        solver="liblinear",
        dual=True,
        max_iter=1000,
        random_state=SPLIT_SEED,
    )
    clf.fit(feat[tr], y)
    p_eval = clf.predict_proba(feat[eval_idx])[:, 1]
    p_pool = clf.predict_proba(feat[pool_idx])[:, 1] if pool_idx.size > 0 else np.empty(0, dtype=np.float64)
    return p_eval, p_pool


def pick_batch(
    pool_idx: np.ndarray,
    pool_scores: np.ndarray,
    batch_size: int,
    strategy: str,
    query_thr: float,
) -> List[int]:
    if pool_idx.size == 0 or batch_size <= 0:
        return []
    n_take = min(batch_size, pool_idx.size)
    if strategy == "borderline":
        order = np.argsort(np.abs(pool_scores - query_thr))
        return [int(pool_idx[i]) for i in order[:n_take]]
    elif strategy == "top":
        order = np.argsort(-pool_scores)
        return [int(pool_idx[i]) for i in order[:n_take]]
    elif strategy == "mix":
        # 60% borderline / 40% top (3 borderline + 2 top for batch=5, 6 + 4 for batch=10)
        n_border = int(round(n_take * 0.6))
        order_b = np.argsort(np.abs(pool_scores - query_thr))
        chosen: List[int] = []
        chosen_set = set()
        for i in order_b:
            if len(chosen) >= n_border:
                break
            g = int(pool_idx[i])
            if g not in chosen_set:
                chosen.append(g)
                chosen_set.add(g)
        order_t = np.argsort(-pool_scores)
        for i in order_t:
            if len(chosen) >= n_take:
                break
            g = int(pool_idx[i])
            if g not in chosen_set:
                chosen.append(g)
                chosen_set.add(g)
        return chosen
    else:
        raise ValueError(f"Unknown strategy: {strategy}")


def simulate_one_seed(
    ds: dict,
    sn: str,
    k: int,
    strategy: str,
    seed: int,
    clustered: bool = False,
    answer_acc: float = 1.0,
    query_thr: float = BASE_THR,
) -> Dict[int, np.ndarray]:
    ti = ds["splits"][sn]["ti"]
    hi = ds["splits"][sn]["hi"]
    req = ds["req"]
    opt = ds["opt"]
    feat = ds["feat"]
    sim = ds["sim"]
    n_labels = len(ds["labels"])

    pos_lists, smp_lists = init_seed_positions(ds, ti, k, clustered=clustered, seed=seed)
    exp_lists: List[List[int]] = [[] for _ in range(n_labels)]
    asked_sets: List[set] = [set(p) for p in pos_lists]

    # Separate RNG for simulated human noise so strategies stay comparable per seed
    noise_rng = np.random.default_rng(5000 + seed * 101)

    # Snapshot other-label examples from INITIAL seed + confirmed positives each round
    def other_ids_for(l_idx: int) -> List[int]:
        out = []
        seen = set()
        for o in range(n_labels):
            if o == l_idx:
                continue
            for g in pos_lists[o]:
                if g not in seen:
                    seen.add(g)
                    out.append(g)
        return out

    # Step 0: initial fit
    out: Dict[int, np.ndarray] = {}
    pool_scores_by_lbl: List[np.ndarray] = []
    pool_idx_by_lbl: List[np.ndarray] = []
    probs_0 = np.zeros((n_labels, len(hi)), dtype=np.float64)

    for l_idx in range(n_labels):
        p_idx = np.array([int(g) for g in ti if int(g) not in asked_sets[l_idx]], dtype=int)
        pe, pp = fit_and_score(
            feat, sim, pos_lists[l_idx], exp_lists[l_idx], smp_lists[l_idx],
            other_ids_for(l_idx), hi, p_idx
        )
        probs_0[l_idx] = pe
        pool_idx_by_lbl.append(p_idx)
        pool_scores_by_lbl.append(pp)
    out[0] = probs_0

    cum = 0
    for b_size in ROUND_BATCHES:
        cum += b_size
        # 1. Pick batch for every label BEFORE updating pos_lists (clean round semantics)
        for l_idx in range(n_labels):
            picked = pick_batch(pool_idx_by_lbl[l_idx], pool_scores_by_lbl[l_idx], b_size, strategy, query_thr)
            for g in picked:
                asked_sets[l_idx].add(g)
                is_true_pos = bool(req[l_idx, g]) or bool(opt[l_idx, g])
                # Flip with probability (1 - answer_acc)
                if answer_acc < 1.0 and noise_rng.random() > answer_acc:
                    answer_yes = not is_true_pos
                else:
                    answer_yes = is_true_pos
                if answer_yes:
                    pos_lists[l_idx].append(g)
                else:
                    exp_lists[l_idx].append(g)

        # 2. Retrain all labels with updated positives & explicit rejections
        probs_c = np.zeros((n_labels, len(hi)), dtype=np.float64)
        for l_idx in range(n_labels):
            p_idx = np.array([int(g) for g in ti if int(g) not in asked_sets[l_idx]], dtype=int)
            pe, pp = fit_and_score(
                feat, sim, pos_lists[l_idx], exp_lists[l_idx], smp_lists[l_idx],
                other_ids_for(l_idx), hi, p_idx
            )
            probs_c[l_idx] = pe
            pool_idx_by_lbl[l_idx] = p_idx
            pool_scores_by_lbl.append(pp) if l_idx >= len(pool_scores_by_lbl) else None
            pool_scores_by_lbl[l_idx] = pp
        if cum in CHECKPOINTS:
            out[cum] = probs_c

    return out


def run_sim(
    ds: dict,
    sn: str,
    k: int,
    strategy: str,
    clustered: bool = False,
    answer_acc: float = 1.0,
    query_thr: float = BASE_THR,
) -> Dict[int, List[np.ndarray]]:
    with ThreadPoolExecutor(max_workers=5) as ex:
        futs = [
            ex.submit(simulate_one_seed, ds, sn, k, strategy, s, clustered, answer_acc, query_thr)
            for s in REALISTIC_SEEDS
        ]
        results = [f.result() for f in futs]
    return {cp: [r[cp] for r in results] for cp in CHECKPOINTS}


def summarize(probs_list: List[np.ndarray], req_h: np.ndarray, opt_h: np.ndarray, thr: float) -> dict:
    ms = [score_metrics(p >= thr, req_h, opt_h) for p in probs_list]
    out = {}
    for key in ("p", "r", "f1", "f05", "tp", "fp", "fn"):
        vals = [m[key] for m in ms]
        out[key] = float(np.mean(vals))
        out[key + "_min"] = float(np.min(vals))
        out[key + "_max"] = float(np.max(vals))
    return out


def fmt(m: dict) -> str:
    return f"{m['p']:.3f}/{m['r']:.3f} F.5={m['f05']:.3f} ({m['fp']:4.1f}/{m['fn']:5.1f})"


def print_per_label(title: str, labels: List[str], probs_list: List[np.ndarray], req_h: np.ndarray, opt_h: np.ndarray, thr: float):
    s = summarize(probs_list, req_h, opt_h, thr)
    print(f"\n{title} — P {s['p']:.3f} R {s['r']:.3f} F1 {s['f1']:.3f} F0.5 {s['f05']:.4f} [{s['f05_min']:.4f}..{s['f05_max']:.4f}] FP {s['fp']:.1f} FN {s['fn']:.1f}")
    print(f"  {'label':28s} {'pos':>4s} {'TP':>5s} {'FP':>5s} {'FN':>5s} {'P':>6s} {'R':>6s}")
    for i, lbl in enumerate(labels):
        ms = [score_metrics((p >= thr)[i : i + 1], req_h[i : i + 1], opt_h[i : i + 1]) for p in probs_list]
        print(
            f"  {lbl:28s} {int(req_h[i].sum()):4d} "
            f"{np.mean([m['tp'] for m in ms]):5.1f} "
            f"{np.mean([m['fp'] for m in ms]):5.1f} "
            f"{np.mean([m['fn'] for m in ms]):5.1f} "
            f"{np.mean([m['p'] for m in ms]):6.3f} "
            f"{np.mean([m['r'] for m in ms]):6.3f}"
        )


def main():
    t0 = time.perf_counter()
    ds1 = prepare_ds("frozen250", "frozen_emails.json")
    ds2 = prepare_ds("frozen1000", "frozen_emails2.json")

    def run_all_splits(tag: str, k: int, strategy: str, clustered: bool = False, answer_acc: float = 1.0, thr: float = BASE_THR):
        t_s = time.perf_counter()
        store = {}
        for ds in (ds1, ds2):
            for sn in ("familiar", "sdisj"):
                store[(ds["name"], sn)] = run_sim(ds, sn, k, strategy, clustered=clustered, answer_acc=answer_acc, query_thr=BASE_THR)
        print(f"  [ran {tag} in {time.perf_counter()-t_s:.1f}s]", flush=True)
        for cp in CHECKPOINTS:
            cols = []
            for ds in (ds1, ds2):
                for sn in ("familiar", "sdisj"):
                    hi = ds["splits"][sn]["hi"]
                    cols.append(fmt(summarize(store[(ds["name"], sn)][cp], ds["req"][:, hi], ds["opt"][:, hi], thr)))
            print(f"  {tag:24s} +{cp:2d} | {cols[0]:>28s} | {cols[1]:>28s} | {cols[2]:>28s} | {cols[3]:>28s}", flush=True)
        return store

    hdr = f"  {'strategy':24s} ans | {'250f P/R F.5 (FP/FN)':>28s} | {'250s P/R F.5 (FP/FN)':>28s} | {'1kf P/R F.5 (FP/FN)':>28s} | {'1ks P/R F.5 (FP/FN)':>28s}"

    print("\n=== EXP 1: k=5 RANDOM START (100% accurate answers, thr=0.45) ===")
    print(hdr)
    k5_border = run_all_splits("k=5 borderline", 5, "borderline")
    k5_top = run_all_splits("k=5 top", 5, "top")
    k5_mix = run_all_splits("k=5 mix (3b+2t)", 5, "mix")

    print("\n=== EXP 2: k=3 & k=10 RANDOM START (100% accurate answers, thr=0.45) ===")
    print(hdr)
    run_all_splits("k=3 borderline", 3, "borderline")
    run_all_splits("k=3 top", 3, "top")
    run_all_splits("k=3 mix (3b+2t)", 3, "mix")
    run_all_splits("k=10 borderline", 10, "borderline")
    run_all_splits("k=10 top", 10, "top")
    run_all_splits("k=10 mix (3b+2t)", 10, "mix")

    print("\n=== EXP 3: k=5 CLUSTERED NEAR-DUPLICATE START (100% accurate answers, thr=0.45) ===")
    print(hdr)
    run_all_splits("clust k=5 borderline", 5, "borderline", clustered=True)
    run_all_splits("clust k=5 top", 5, "top", clustered=True)
    run_all_splits("clust k=5 mix (3b+2t)", 5, "mix", clustered=True)

    print("\n=== EXP 4: k=5 IMPERFECT ANSWERS (90% accurate, 10% flipped, thr=0.45) ===")
    print(hdr)
    run_all_splits("90% k=5 borderline", 5, "borderline", answer_acc=0.90)
    run_all_splits("90% k=5 top", 5, "top", answer_acc=0.90)
    run_all_splits("90% k=5 mix (3b+2t)", 5, "mix", answer_acc=0.90)

    print("\n=== EXP 5: THRESHOLD SWEEP (k=5 borderline, 0 / 10 / 40 answers) — familiar-only vs sdisj untouched ===")
    for cp in CHECKPOINTS:
        print(f"\n  --- +{cp} borderline answers (k=5 start) ---")
        print(f"  {'thr':>5s} | {'famF.5':>6s} | {'250f P/R F.5 (FP/FN)':>28s} | {'250s P/R F.5 (FP/FN)':>28s} | {'1kf P/R F.5 (FP/FN)':>28s} | {'1ks P/R F.5 (FP/FN)':>28s}")
        best_fam = None
        for t in THR_SWEEP:
            ms = []
            for ds in (ds1, ds2):
                for sn in ("familiar", "sdisj"):
                    hi = ds["splits"][sn]["hi"]
                    ms.append(summarize(k5_border[(ds["name"], sn)][cp], ds["req"][:, hi], ds["opt"][:, hi], t))
            fam_f05 = 0.5 * (ms[0]["f05"] + ms[2]["f05"])
            if best_fam is None or fam_f05 > best_fam[0]:
                best_fam = (fam_f05, t)
            print(f"  {t:5.2f} | {fam_f05:6.4f} | {fmt(ms[0]):>28s} | {fmt(ms[1]):>28s} | {fmt(ms[2]):>28s} | {fmt(ms[3]):>28s}")
        print(f"  => familiar-selected best thr at +{cp} answers: {best_fam[1]:.2f} (famF.5={best_fam[0]:.4f})")

    print("\n=== EXP 6: THRESHOLD SWEEP (k=5 mix 3b+2t, 0 / 10 / 40 answers) ===")
    for cp in CHECKPOINTS:
        print(f"\n  --- +{cp} mix answers (k=5 start) ---")
        print(f"  {'thr':>5s} | {'famF.5':>6s} | {'250f P/R F.5 (FP/FN)':>28s} | {'250s P/R F.5 (FP/FN)':>28s} | {'1kf P/R F.5 (FP/FN)':>28s} | {'1ks P/R F.5 (FP/FN)':>28s}")
        for t in THR_SWEEP:
            ms = []
            for ds in (ds1, ds2):
                for sn in ("familiar", "sdisj"):
                    hi = ds["splits"][sn]["hi"]
                    ms.append(summarize(k5_mix[(ds["name"], sn)][cp], ds["req"][:, hi], ds["opt"][:, hi], t))
            fam_f05 = 0.5 * (ms[0]["f05"] + ms[2]["f05"])
            print(f"  {t:5.2f} | {fam_f05:6.4f} | {fmt(ms[0]):>28s} | {fmt(ms[1]):>28s} | {fmt(ms[2]):>28s} | {fmt(ms[3]):>28s}")

    print("\n=== EXP 7: PER-LABEL BREAKDOWN (k=5 random start, thr=0.45: 0 vs +10 vs +40 mix) ===")
    for cp in (0, 10, 40):
        for ds in (ds1, ds2):
            for sn in ("familiar", "sdisj"):
                hi = ds["splits"][sn]["hi"]
                print_per_label(
                    f"{ds['name']}/{sn} k=5 +{cp} mix [thr=0.45]",
                    ds["labels"],
                    k5_mix[(ds["name"], sn)][cp],
                    ds["req"][:, hi],
                    ds["opt"][:, hi],
                    BASE_THR,
                )

    print(f"\nTotal active-learning benchmark runtime: {time.perf_counter() - t0:.1f}s", flush=True)


if __name__ == "__main__":
    main()
