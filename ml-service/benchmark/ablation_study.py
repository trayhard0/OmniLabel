"""Leak-free ablation of cleaner-negative, embedding, word n-gram, and field-weight changes.

Protocol (strictly matches eval_label_model.py):
  - Datasets: frozen_emails.json (250/7) and frozen_emails2.json (1000/15, optional_labels neutral).
  - Deterministic 70/30 splits (SPLIT_SEED=42): familiar (stratified) and sdisj (sender-disjoint).
  - 10 random seeds (0..9) per split.
  - k in (3, 5, 10), capped at available tuning positives per label.
  - Selection STRICTLY on familiar splits only (frozen250/familiar + frozen1000/familiar).
  - Sender-disjoint splits reported UNTOUCHED.
  - No ground-truth exclusion when sampling negatives or gathering other-label examples
    (cross-label overlap is realistic and measured directly).

Run from ml-service/:
    python benchmark/ablation_study.py --stage 1
    python benchmark/ablation_study.py --stage 2 --neg-n 200 --pos-cut 0.50 --oth-cut 0.75 --C 8.0 --thr 0.40
"""

import argparse
import math
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

import numpy as np
from scipy import sparse
from sklearn.feature_extraction.text import HashingVectorizer
from sklearn.linear_model import LogisticRegression

BENCH_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH_DIR.parent))

from eval_label_model import (  # noqa: E402
    REALISTIC_SEEDS,
    SPLIT_SEED,
    TUNE_FRAC,
    load_dataset,
    score_metrics,
    sender_disjoint_split,
    stratified_split,
)

# Current production baseline
BASE_C = 2.0
BASE_THR = 0.55
BASE_WEIGHTS = (0.33, 0.33, 0.34)
MIN_SAMPLED_NEG = 20
NEG_PER_POS = 5


def encode_dataset(
    model_name: str,
    emails: List[dict],
    weights: Tuple[float, float, float],
    raw_cache: Dict[Tuple[str, str], Tuple[np.ndarray, np.ndarray, np.ndarray]],
    ds_name: str,
) -> np.ndarray:
    key = (model_name, ds_name)
    if key not in raw_cache:
        from sentence_transformers import SentenceTransformer

        st = _get_st(model_name)
        s_txt = [(e.get("sender") or e.get("subject") or "Unknown sender").strip() or "Unknown sender" for e in emails]
        j_txt = [(e.get("subject") or "Empty subject").strip() or "Empty subject" for e in emails]
        b_txt = [(e.get("snippet") or e.get("subject") or "Empty snippet").strip() or "Empty snippet" for e in emails]
        v_s = st.encode(s_txt, show_progress_bar=False, normalize_embeddings=True).astype(np.float32)
        v_j = st.encode(j_txt, show_progress_bar=False, normalize_embeddings=True).astype(np.float32)
        v_b = st.encode(b_txt, show_progress_bar=False, normalize_embeddings=True).astype(np.float32)
        raw_cache[key] = (v_s, v_j, v_b)
    v_s, v_j, v_b = raw_cache[key]
    return np.hstack([
        v_s * math.sqrt(weights[0]),
        v_j * math.sqrt(weights[1]),
        v_b * math.sqrt(weights[2]),
    ])


_ST_MODELS: Dict[str, Any] = {}


def _get_st(model_name: str):
    if model_name not in _ST_MODELS:
        from sentence_transformers import SentenceTransformer

        t0 = time.perf_counter()
        print(f"[ablate] Loading {model_name}...", flush=True)
        _ST_MODELS[model_name] = SentenceTransformer(model_name)
        print(f"[ablate] Loaded {model_name} in {time.perf_counter() - t0:.2f}s", flush=True)
    return _ST_MODELS[model_name]


def build_word_features(emails: List[dict], n_features: int = 2**15, word_weight: float = 0.5):
    texts = [
        f"{(e.get('sender') or '').strip()} {(e.get('subject') or '').strip()} {(e.get('snippet') or '').strip()}"
        for e in emails
    ]
    vec = HashingVectorizer(
        ngram_range=(1, 2),
        n_features=n_features,
        alternate_sign=False,
        norm="l2",
        lowercase=True,
    )
    mat = vec.transform(texts).astype(np.float32)
    return mat * math.sqrt(word_weight)


def make_seed_draws(splits: dict, req: np.ndarray, k: int, n_labels: int, neg_pool_n: Optional[int]):
    """Build deterministic draws per split and seed.

    For each seed, pick random k positives per label (capped at available).
    Also draw a random negative candidate pool of size `neg_pool_n` (or baseline max(20, 5*k))
    from tuning pool excluding ONLY that label's chosen positives.
    """
    draws: Dict[str, List[List[Tuple[np.ndarray, np.ndarray]]]] = {}
    for sn, sp in splits.items():
        ti = sp["ti"]
        by_seed = []
        for s in REALISTIC_SEEDS:
            rng = np.random.default_rng(1000 + s)
            per_label = []
            for l_idx in range(n_labels):
                pos_pool = ti[req[l_idx, ti]]
                k_take = min(k, len(pos_pool))
                chosen = rng.choice(pos_pool, size=k_take, replace=False)
                chosen_set = set(int(g) for g in chosen)
                unl_pool = np.array([int(g) for g in ti if int(g) not in chosen_set], dtype=int)
                if neg_pool_n is None:
                    n_neg = min(len(unl_pool), max(MIN_SAMPLED_NEG, k_take * NEG_PER_POS))
                else:
                    n_neg = min(len(unl_pool), neg_pool_n)
                neg_cands = rng.choice(unl_pool, size=n_neg, replace=False)
                per_label.append((chosen, neg_cands))
            by_seed.append(per_label)
        draws[sn] = by_seed
    return draws


def prepare_meta(name: str, filename: str) -> dict:
    emails, labels, req, opt = load_dataset(BENCH_DIR / filename)
    tune_size = int(round(len(emails) * TUNE_FRAC))
    st_t, st_h = stratified_split(req, labels, tune_size, SPLIT_SEED)
    sd_t, sd_h = sender_disjoint_split(emails, req, len(emails) - tune_size, SPLIT_SEED)
    return {
        "name": name,
        "emails": emails,
        "labels": labels,
        "req": req,
        "opt": opt,
        "splits": {
            "familiar": {"ti": st_t, "hi": st_h},
            "sdisj": {"ti": sd_t, "hi": sd_h},
        },
    }


def eval_config(
    ds: dict,
    X_dense: np.ndarray,
    X_fit: Any,  # dense np.ndarray or scipy csr_matrix
    pair_sim: np.ndarray,
    draws_for_split: List[List[Tuple[np.ndarray, np.ndarray]]],
    hi: np.ndarray,
    C: float,
    cw: Optional[str],
    pos_cut: Optional[float],
    oth_cut: Optional[float],
    return_stats: bool = False,
):
    """Fit all labels across 10 seeds and return list of probability matrices [n_labels, len(hi)]."""
    n_labels = len(ds["labels"])
    is_sparse = sparse.issparse(X_fit)
    probs_list: List[np.ndarray] = []
    stats = {"dropped_sampled": 0, "kept_sampled": 0, "added_other": 0, "dropped_other": 0, "true_pos_in_other": 0, "true_pos_in_sampled": 0}
    req = ds["req"]
    X_h = X_fit[hi]

    for seed_labels in draws_for_split:
        probs = np.zeros((n_labels, len(hi)), dtype=np.float64)
        for l_idx in range(n_labels):
            pos_g, neg_cands = seed_labels[l_idx]
            pos_set = set(int(g) for g in pos_g)

            # 1. Sampled negatives (optionally filtered by max cosine to any positive)
            if pos_cut is not None and len(neg_cands) > 0:
                max_sim = pair_sim[np.ix_(neg_cands, pos_g)].max(axis=1)
                keep_mask = max_sim <= pos_cut
                kept = neg_cands[keep_mask]
                if len(kept) == 0:
                    # Safety fallback: keep lowest-similarity half if cutoff dropped everything
                    order = np.argsort(max_sim)
                    kept = neg_cands[order[: max(1, min(10, len(neg_cands)))]]
                stats["dropped_sampled"] += int(len(neg_cands) - len(kept))
                kept_sampled = kept
            else:
                kept_sampled = neg_cands
            stats["kept_sampled"] += int(len(kept_sampled))
            if return_stats and len(kept_sampled) > 0:
                stats["true_pos_in_sampled"] += int(req[l_idx, kept_sampled].sum())

            neg_list = [int(g) for g in kept_sampled]
            neg_set = set(neg_list)

            # 2. Other labels' chosen examples (optionally filtered by max cosine <= oth_cut)
            if oth_cut is not None:
                oth_ids = []
                for o_idx in range(n_labels):
                    if o_idx == l_idx:
                        continue
                    for og in seed_labels[o_idx][0]:
                        ogi = int(og)
                        if ogi not in pos_set and ogi not in neg_set:
                            neg_set.add(ogi)  # dedup
                            oth_ids.append(ogi)
                if oth_ids:
                    oth_arr = np.array(oth_ids, dtype=int)
                    max_sim_oth = pair_sim[np.ix_(oth_arr, pos_g)].max(axis=1)
                    keep_oth = oth_arr[max_sim_oth <= oth_cut]
                    stats["added_other"] += int(len(keep_oth))
                    stats["dropped_other"] += int(len(oth_arr) - len(keep_oth))
                    if return_stats and len(keep_oth) > 0:
                        stats["true_pos_in_other"] += int(req[l_idx, keep_oth].sum())
                    neg_list.extend(int(g) for g in keep_oth)

            neg_g = np.array(neg_list, dtype=int)
            tr = np.concatenate([pos_g, neg_g])
            y = np.concatenate([np.ones(len(pos_g), dtype=int), np.zeros(len(neg_g), dtype=int)])
            clf = LogisticRegression(C=C, class_weight=cw, max_iter=1000, random_state=SPLIT_SEED)
            clf.fit(X_fit[tr], y)
            probs[l_idx] = clf.predict_proba(X_h)[:, 1]
        probs_list.append(probs)

    if return_stats:
        return probs_list, stats
    return probs_list


def summarize(probs_list: List[np.ndarray], req_h: np.ndarray, opt_h: np.ndarray, thr: float) -> dict:
    ms = [score_metrics(p >= thr, req_h, opt_h) for p in probs_list]
    out = {}
    for k in ("p", "r", "f1", "f05", "tp", "fp", "fn"):
        vals = [m[k] for m in ms]
        out[k] = float(np.mean(vals))
        out[k + "_min"] = float(np.min(vals))
        out[k + "_max"] = float(np.max(vals))
    return out


def print_row(tag: str, m250f, m250s, m1kf, m1ks):
    print(
        f"{tag:34s} | "
        f"{m250f['p']:.3f}/{m250f['r']:.3f} F.5={m250f['f05']:.3f} ({m250f['fp']:4.1f}/{m250f['fn']:4.1f}) | "
        f"{m250s['p']:.3f}/{m250s['r']:.3f} F.5={m250s['f05']:.3f} ({m250s['fp']:4.1f}/{m250s['fn']:4.1f}) | "
        f"{m1kf['p']:.3f}/{m1kf['r']:.3f} F.5={m1kf['f05']:.3f} ({m1kf['fp']:4.1f}/{m1kf['fn']:5.1f}) | "
        f"{m1ks['p']:.3f}/{m1ks['r']:.3f} F.5={m1ks['f05']:.3f} ({m1ks['fp']:4.1f}/{m1ks['fn']:5.1f})"
    )


def print_per_label(title: str, labels: List[str], probs_list, req_h, opt_h, thr: float):
    s = summarize(probs_list, req_h, opt_h, thr)
    print(
        f"\n{title} — P {s['p']:.3f} R {s['r']:.3f} F1 {s['f1']:.3f} F0.5 {s['f05']:.4f} "
        f"[{s['f05_min']:.4f}..{s['f05_max']:.4f}] FP {s['fp']:.1f} FN {s['fn']:.1f}"
    )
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


def run_stage1():
    t0 = time.perf_counter()
    ds1 = prepare_meta("frozen250", "frozen_emails.json")
    ds2 = prepare_meta("frozen1000", "frozen_emails2.json")
    raw_cache = {}
    X1 = encode_dataset("all-MiniLM-L6-v2", ds1["emails"], BASE_WEIGHTS, raw_cache, "frozen250")
    X2 = encode_dataset("all-MiniLM-L6-v2", ds2["emails"], BASE_WEIGHTS, raw_cache, "frozen1000")
    S1 = X1 @ X1.T
    S2 = X2 @ X2.T

    # Baseline across k=3, 5, 10
    print("\n=== BASELINE (all-MiniLM-L6-v2, weights=0.33/0.33/0.34, sample=max(20,5k), C=2.0, bal, thr=0.55) ===")
    print(f"{'config':34s} | {'250f P/R F.5 (FP/FN)':>27s} | {'250s P/R F.5 (FP/FN)':>27s} | {'1kf P/R F.5 (FP/FN)':>28s} | {'1ks P/R F.5 (FP/FN)':>28s}")
    base_metrics = {}
    for k in (3, 5, 10):
        d1 = make_seed_draws(ds1["splits"], ds1["req"], k, len(ds1["labels"]), neg_pool_n=None)
        d2 = make_seed_draws(ds2["splits"], ds2["req"], k, len(ds2["labels"]), neg_pool_n=None)
        p = {}
        for sn in ("familiar", "sdisj"):
            p[("250", sn)] = eval_config(ds1, X1, X1, S1, d1[sn], ds1["splits"][sn]["hi"], BASE_C, "balanced", None, None)
            p[("1k", sn)] = eval_config(ds2, X2, X2, S2, d2[sn], ds2["splits"][sn]["hi"], BASE_C, "balanced", None, None)
        ms = [
            summarize(p[("250", "familiar")], ds1["req"][:, ds1["splits"]["familiar"]["hi"]], ds1["opt"][:, ds1["splits"]["familiar"]["hi"]], BASE_THR),
            summarize(p[("250", "sdisj")], ds1["req"][:, ds1["splits"]["sdisj"]["hi"]], ds1["opt"][:, ds1["splits"]["sdisj"]["hi"]], BASE_THR),
            summarize(p[("1k", "familiar")], ds2["req"][:, ds2["splits"]["familiar"]["hi"]], ds2["opt"][:, ds2["splits"]["familiar"]["hi"]], BASE_THR),
            summarize(p[("1k", "sdisj")], ds2["req"][:, ds2["splits"]["sdisj"]["hi"]], ds2["opt"][:, ds2["splits"]["sdisj"]["hi"]], BASE_THR),
        ]
        base_metrics[k] = ms
        print_row(f"BASELINE k={k}", *ms)

    # Step 1A: Isolate each cleaner-negative piece at k=10 (familiar-tuned check)
    d1_200 = make_seed_draws(ds1["splits"], ds1["req"], 10, len(ds1["labels"]), neg_pool_n=200)
    d2_200 = make_seed_draws(ds2["splits"], ds2["req"], 10, len(ds2["labels"]), neg_pool_n=200)

    print("\n=== STEP 1A: ISOLATED CLEANER-NEGATIVE PIECES AT k=10 (familiar-only selection, showing sdisj untouched) ===")
    iso_cfgs = [
        ("sample=200 only (C=2, thr=.55)", 2.0, "balanced", None, None, 0.55),
        ("sample=200 drop>0.50 (C=2, .55)", 2.0, "balanced", 0.50, None, 0.55),
        ("sample=200 drop>0.50 (C=8, .40)", 8.0, "balanced", 0.50, None, 0.40),
        ("sample=200 +oth<=0.75 (C=2,.55)", 2.0, "balanced", None, 0.75, 0.55),
        ("sample=200 drop>.5+oth<=.75 C2 .55", 2.0, "balanced", 0.50, 0.75, 0.55),
        ("LOW-THR: 200 d>.5 o<=.75 C8 .40", 8.0, "balanced", 0.50, 0.75, 0.40),
        ("LOW-THR: 200 d>.5 o<=.75 C8 .45", 8.0, "balanced", 0.50, 0.75, 0.45),
        ("LOW-THR: 200 d>.5 o<=.75 C8 .50", 8.0, "balanced", 0.50, 0.75, 0.50),
    ]
    for label_txt, C, cw, pcut, ocut, thr in iso_cfgs:
        ms = []
        for ds, X, S, d in ((ds1, X1, S1, d1_200), (ds2, X2, S2, d2_200)):
            for sn in ("familiar", "sdisj"):
                pl = eval_config(ds, X, X, S, d[sn], ds["splits"][sn]["hi"], C, cw, pcut, ocut)
                ms.append(summarize(pl, ds["req"][:, ds["splits"][sn]["hi"]], ds["opt"][:, ds["splits"][sn]["hi"]], thr))
        print_row(label_txt, *ms)

    # Step 1B: Strict FAMILIAR-ONLY grid search over (pos_cut, oth_cut, C, thr) at k=10
    print("\n=== STEP 1B: FAMILIAR-ONLY GRID SEARCH (k=10, sample=200, class_weight=balanced) ===", flush=True)
    POS_CUTS = [0.45, 0.50, 0.55, 0.60, None]
    OTH_CUTS = [0.65, 0.75, None]
    CS = [2.0, 4.0, 8.0]
    THRS = [0.35, 0.40, 0.45, 0.50, 0.55, 0.60]

    # Collect familiar candidates
    fam_results = []
    # Also track matched-precision recall candidates (fam P >= baseline fam P)
    base_p250f = base_metrics[10][0]["p"]
    base_p1kf = base_metrics[10][2]["p"]
    for pcut in POS_CUTS:
        for ocut in OTH_CUTS:
            for C in CS:
                t_c = time.perf_counter()
                p250f = eval_config(ds1, X1, X1, S1, d1_200["familiar"], ds1["splits"]["familiar"]["hi"], C, "balanced", pcut, ocut)
                p1kf = eval_config(ds2, X2, X2, S2, d2_200["familiar"], ds2["splits"]["familiar"]["hi"], C, "balanced", pcut, ocut)
                print(f"  [grid] pos_cut={pcut} oth_cut={ocut} C={C} ({time.perf_counter()-t_c:.1f}s)", flush=True)
                for thr in THRS:
                    m250f = summarize(p250f, ds1["req"][:, ds1["splits"]["familiar"]["hi"]], ds1["opt"][:, ds1["splits"]["familiar"]["hi"]], thr)
                    m1kf = summarize(p1kf, ds2["req"][:, ds2["splits"]["familiar"]["hi"]], ds2["opt"][:, ds2["splits"]["familiar"]["hi"]], thr)
                    fam_f05 = 0.5 * (m250f["f05"] + m1kf["f05"])
                    fam_p = 0.5 * (m250f["p"] + m1kf["p"])
                    fam_r = 0.5 * (m250f["r"] + m1kf["r"])
                    fam_results.append((fam_f05, fam_p, fam_r, pcut, ocut, C, thr, m250f, m1kf))

    fam_results.sort(key=lambda r: r[0], reverse=True)
    print("Top 10 by FAMILIAR mean F0.5:")
    for fam_f05, fam_p, fam_r, pcut, ocut, C, thr, m250f, m1kf in fam_results[:10]:
        print(
            f"  pos>{str(pcut):>4s} oth<={str(ocut):>4s} C={C:3.1f} thr={thr:.2f} | "
            f"famF.5={fam_f05:.4f} (P={fam_p:.3f} R={fam_r:.3f}) | "
            f"250f {m250f['p']:.3f}/{m250f['r']:.3f} ({m250f['fp']:.1f}/{m250f['fn']:.1f}) | "
            f"1kf {m1kf['p']:.3f}/{m1kf['r']:.3f} ({m1kf['fp']:.1f}/{m1kf['fn']:.1f})"
        )

    # Also top 5 precision-matched on familiar (1kf P >= base_1kf_P - 0.01 AND 250f P >= base_250f_P - 0.02)
    pm = [r for r in fam_results if r[8]["p"] >= base_p1kf - 0.01 and r[7]["p"] >= base_p250f - 0.02]
    pm.sort(key=lambda r: r[2], reverse=True)
    print(f"\nTop 5 PRECISION-MATCHED on familiar (250f P>={base_p250f-0.02:.3f}, 1kf P>={base_p1kf-0.01:.3f}) sorted by fam R:")
    for fam_f05, fam_p, fam_r, pcut, ocut, C, thr, m250f, m1kf in pm[:5]:
        print(
            f"  pos>{str(pcut):>4s} oth<={str(ocut):>4s} C={C:3.1f} thr={thr:.2f} | "
            f"famF.5={fam_f05:.4f} (P={fam_p:.3f} R={fam_r:.3f}) | "
            f"250f {m250f['p']:.3f}/{m250f['r']:.3f} ({m250f['fp']:.1f}/{m250f['fn']:.1f}) | "
            f"1kf {m1kf['p']:.3f}/{m1kf['r']:.3f} ({m1kf['fp']:.1f}/{m1kf['fn']:.1f})"
        )

    # Also top 5 precision-matched for balanced=None (check whether balanced helps or hurts with cleaner negs)
    print("\nQuick check: class_weight=None on best F0.5 & low-threshold candidate (familiar-only):")
    best = fam_results[0]
    for label_t, pcut, ocut, C, thr in [
        ("fam-best", best[3], best[4], best[5], best[6]),
        ("low-thr", 0.50, 0.75, 8.0, 0.40),
    ]:
        p250f = eval_config(ds1, X1, X1, S1, d1_200["familiar"], ds1["splits"]["familiar"]["hi"], C, None, pcut, ocut)
        p1kf = eval_config(ds2, X2, X2, S2, d2_200["familiar"], ds2["splits"]["familiar"]["hi"], C, None, pcut, ocut)
        m250f = summarize(p250f, ds1["req"][:, ds1["splits"]["familiar"]["hi"]], ds1["opt"][:, ds1["splits"]["familiar"]["hi"]], thr)
        m1kf = summarize(p1kf, ds2["req"][:, ds2["splits"]["familiar"]["hi"]], ds2["opt"][:, ds2["splits"]["familiar"]["hi"]], thr)
        print(f"  {label_t:10s} cw=None: famF.5={0.5*(m250f['f05']+m1kf['f05']):.4f} | 250f {m250f['p']:.3f}/{m250f['r']:.3f} ({m250f['fp']:.1f}/{m250f['fn']:.1f}) | 1kf {m1kf['p']:.3f}/{m1kf['r']:.3f} ({m1kf['fp']:.1f}/{m1kf['fn']:.1f})")

    # Evaluate FAMILIAR-BEST & top precision-matched on ALL 4 splits at k=3, 5, 10!
    eval_list = [("FAM-BEST F0.5", best[3], best[4], best[5], best[6])]
    if pm:
        p0 = pm[0]
        if (p0[3], p0[4], p0[5], p0[6]) != (best[3], best[4], best[5], best[6]):
            eval_list.append(("FAM-BEST P-MATCH", p0[3], p0[4], p0[5], p0[6]))
    if (0.50, 0.75, 8.0, 0.40) not in [(x[1], x[2], x[3], x[4]) for x in eval_list]:
        eval_list.append(("LOW-THR (d>.5,o<=.75,C8,.40)", 0.50, 0.75, 8.0, 0.40))

    print("\n=== STEP 1C: FULL EVALUATION ACROSS k=3, 5, 10 (sdisj UNTOUCHED) ===")
    for name_t, pcut, ocut, C, thr in eval_list:
        print(f"\n--- {name_t}: sample=200, pos_cut={pcut}, oth_cut={ocut}, C={C}, cw=balanced, thr={thr} ---")
        for k in (3, 5, 10):
            d1 = make_seed_draws(ds1["splits"], ds1["req"], k, len(ds1["labels"]), neg_pool_n=200)
            d2 = make_seed_draws(ds2["splits"], ds2["req"], k, len(ds2["labels"]), neg_pool_n=200)
            ms = []
            st_notes = []
            probs_store = {}
            for ds, X, S, d in ((ds1, X1, S1, d1), (ds2, X2, S2, d2)):
                for sn in ("familiar", "sdisj"):
                    pl, st = eval_config(ds, X, X, S, d[sn], ds["splits"][sn]["hi"], C, "balanced", pcut, ocut, return_stats=True)
                    probs_store[(ds["name"], sn)] = pl
                    ms.append(summarize(pl, ds["req"][:, ds["splits"][sn]["hi"]], ds["opt"][:, ds["splits"][sn]["hi"]], thr))
                    if k == 10 and sn == "familiar":
                        st_notes.append(f"{ds['name']}: kept_s={st['kept_sampled']/10/len(ds['labels']):.1f} drop_s={st['dropped_sampled']/10/len(ds['labels']):.1f} tp_in_s={st['true_pos_in_sampled']/10/len(ds['labels']):.2f} add_o={st['added_other']/10/len(ds['labels']):.1f} drop_o={st['dropped_other']/10/len(ds['labels']):.1f} tp_in_o={st['true_pos_in_other']/10/len(ds['labels']):.2f}")
            print_row(f"k={k} (vs base)", *ms)
            b = base_metrics[k]
            print(
                f"  delta vs BASE k={k}: "
                f"250f dP={ms[0]['p']-b[0]['p']:+.3f} dR={ms[0]['r']-b[0]['r']:+.3f} dF.5={ms[0]['f05']-b[0]['f05']:+.3f} | "
                f"250s dP={ms[1]['p']-b[1]['p']:+.3f} dR={ms[1]['r']-b[1]['r']:+.3f} dF.5={ms[1]['f05']-b[1]['f05']:+.3f} | "
                f"1kf dP={ms[2]['p']-b[2]['p']:+.3f} dR={ms[2]['r']-b[2]['r']:+.3f} dF.5={ms[2]['f05']-b[2]['f05']:+.3f} | "
                f"1ks dP={ms[3]['p']-b[3]['p']:+.3f} dR={ms[3]['r']-b[3]['r']:+.3f} dF.5={ms[3]['f05']-b[3]['f05']:+.3f}"
            )
            if k == 10:
                print("  avg/label/seed neg stats: " + " | ".join(st_notes))
                for ds in (ds1, ds2):
                    for sn in ("familiar", "sdisj"):
                        print_per_label(
                            f"  {ds['name']}/{sn} k=10 [{name_t}]",
                            ds["labels"],
                            probs_store[(ds["name"], sn)],
                            ds["req"][:, ds["splits"][sn]["hi"]],
                            ds["opt"][:, ds["splits"][sn]["hi"]],
                            thr,
                        )

    print(f"\nStage 1 total runtime: {time.perf_counter() - t0:.2f}s")


def run_stage2(neg_n: int, pos_cut: Optional[float], oth_cut: Optional[float], C: float, cw: Optional[str], thr: float):
    t0 = time.perf_counter()
    ds1 = prepare_meta("frozen250", "frozen_emails.json")
    ds2 = prepare_meta("frozen1000", "frozen_emails2.json")
    raw_cache = {}

    def eval_stack(name: str, model_name: str, weights: Tuple[float, float, float], word_weight: float, tune_thr: bool = False):
        X1 = encode_dataset(model_name, ds1["emails"], weights, raw_cache, "frozen250")
        X2 = encode_dataset(model_name, ds2["emails"], weights, raw_cache, "frozen1000")
        S1 = X1 @ X1.T
        S2 = X2 @ X2.T
        if word_weight > 0:
            W1 = build_word_features(ds1["emails"], word_weight=word_weight)
            W2 = build_word_features(ds2["emails"], word_weight=word_weight)
            F1 = sparse.hstack([sparse.csr_matrix(X1), W1]).tocsr()
            F2 = sparse.hstack([sparse.csr_matrix(X2), W2]).tocsr()
        else:
            F1, F2 = X1, X2

        # Familiar-only threshold sweep if requested
        chosen_thr = thr
        if tune_thr:
            d1 = make_seed_draws(ds1["splits"], ds1["req"], 10, len(ds1["labels"]), neg_pool_n=neg_n)
            d2 = make_seed_draws(ds2["splits"], ds2["req"], 10, len(ds2["labels"]), neg_pool_n=neg_n)
            p250f = eval_config(ds1, X1, F1, S1, d1["familiar"], ds1["splits"]["familiar"]["hi"], C, cw, pos_cut, oth_cut)
            p1kf = eval_config(ds2, X2, F2, S2, d2["familiar"], ds2["splits"]["familiar"]["hi"], C, cw, pos_cut, oth_cut)
            best_t, best_f = thr, -1.0
            for t in (0.35, 0.40, 0.45, 0.50, 0.55, 0.60, 0.65):
                m1 = summarize(p250f, ds1["req"][:, ds1["splits"]["familiar"]["hi"]], ds1["opt"][:, ds1["splits"]["familiar"]["hi"]], t)
                m2 = summarize(p1kf, ds2["req"][:, ds2["splits"]["familiar"]["hi"]], ds2["opt"][:, ds2["splits"]["familiar"]["hi"]], t)
                f = 0.5 * (m1["f05"] + m2["f05"])
                if f > best_f:
                    best_f, best_t = f, t
            chosen_thr = best_t

        print(f"\n=== {name} (model={model_name}, w={weights}, word_w={word_weight}, C={C}, cw={cw}, thr={chosen_thr}) ===")
        res = {}
        for k in (3, 5, 10):
            d1 = make_seed_draws(ds1["splits"], ds1["req"], k, len(ds1["labels"]), neg_pool_n=neg_n)
            d2 = make_seed_draws(ds2["splits"], ds2["req"], k, len(ds2["labels"]), neg_pool_n=neg_n)
            ms = []
            for ds, X, F, S, d in ((ds1, X1, F1, S1, d1), (ds2, X2, F2, S2, d2)):
                for sn in ("familiar", "sdisj"):
                    pl = eval_config(ds, X, F, S, d[sn], ds["splits"][sn]["hi"], C, cw, pos_cut, oth_cut)
                    ms.append(summarize(pl, ds["req"][:, ds["splits"][sn]["hi"]], ds["opt"][:, ds["splits"][sn]["hi"]], chosen_thr))
            res[k] = ms
            print_row(f"k={k} thr={chosen_thr:.2f}", *ms)
        return res, chosen_thr

    # Measure timing per model/config for 1 email and 25 emails warm
    def bench_timing(label_t: str, model_name: str, weights: Tuple[float, float, float], word_weight: float):
        st = _get_st(model_name)
        sample_emails = ds2["emails"][:25]
        # Build 15 dummy models matching frozen1000 dimension
        dim = st.get_sentence_embedding_dimension() * 3 + (2**15 if word_weight > 0 else 0)
        rng = np.random.default_rng(0)
        W = rng.normal(size=(15, dim)).astype(np.float32)
        b = np.zeros(15, dtype=np.float32)
        vec = HashingVectorizer(ngram_range=(1, 2), n_features=2**15, alternate_sign=False, norm="l2", lowercase=True) if word_weight > 0 else None

        def run_once(ems):
            t_s = time.perf_counter()
            s_t = [(e.get("sender") or e.get("subject") or "Unknown sender").strip() or "Unknown sender" for e in ems]
            j_t = [(e.get("subject") or "Empty subject").strip() or "Empty subject" for e in ems]
            b_t = [(e.get("snippet") or e.get("subject") or "Empty snippet").strip() or "Empty snippet" for e in ems]
            vs = st.encode(s_t, show_progress_bar=False, normalize_embeddings=True) * math.sqrt(weights[0])
            vj = st.encode(j_t, show_progress_bar=False, normalize_embeddings=True) * math.sqrt(weights[1])
            vb = st.encode(b_t, show_progress_bar=False, normalize_embeddings=True) * math.sqrt(weights[2])
            Xd = np.hstack([vs, vj, vb])
            if vec is not None:
                tx = [f"{(e.get('sender') or '').strip()} {(e.get('subject') or '').strip()} {(e.get('snippet') or '').strip()}" for e in ems]
                Xw = vec.transform(tx) * math.sqrt(word_weight)
                _ = Xd @ W[:, : Xd.shape[1]].T + (Xw @ W[:, Xd.shape[1] :].T) + b
            else:
                _ = Xd @ W.T + b
            return (time.perf_counter() - t_s) * 1000.0

        # Warmup
        run_once(sample_emails[:1])
        run_once(sample_emails)
        t1 = [run_once(sample_emails[:1]) for _ in range(5)]
        t25 = [run_once(sample_emails) for _ in range(3)]
        print(f"  TIMING {label_t}: 1-email avg={np.mean(t1):.2f}ms max={np.max(t1):.2f}ms | 25-email avg={np.mean(t25):.2f}ms ({np.mean(t25)/25:.2f}ms/email)")

    print("\n=== STAGE 2: ONE-AT-A-TIME ABLATIONS ON TOP OF CLEANER NEGATIVES ===")
    base_s2, _ = eval_stack("0. Cleaner-Neg Base (MiniLM, eq)", "all-MiniLM-L6-v2", BASE_WEIGHTS, 0.0)
    bench_timing("MiniLM eq", "all-MiniLM-L6-v2", BASE_WEIGHTS, 0.0)

    # (a) bge-small-en-v1.5 (with both fixed thr and familiar-tuned thr)
    bge_res, bge_thr = eval_stack("A. +BAAI/bge-small-en-v1.5 (fam-thr)", "BAAI/bge-small-en-v1.5", BASE_WEIGHTS, 0.0, tune_thr=True)
    bench_timing("bge-small eq", "BAAI/bge-small-en-v1.5", BASE_WEIGHTS, 0.0)
    if bge_thr != thr:
        eval_stack("A0. +BAAI/bge-small-en-v1.5 (same thr)", "BAAI/bge-small-en-v1.5", BASE_WEIGHTS, 0.0, tune_thr=False)

    # (b) Word features hashed 1-2gram weight 0.5 on MiniLM
    w_res, w_thr = eval_stack("B. +word 1-2gram w=0.5 on MiniLM", "all-MiniLM-L6-v2", BASE_WEIGHTS, 0.5, tune_thr=True)
    bench_timing("MiniLM + word0.5", "all-MiniLM-L6-v2", BASE_WEIGHTS, 0.5)

    # (c) Subject field weights 0.25/0.50/0.25 on MiniLM
    fw_res, fw_thr = eval_stack("C. +weights 0.25/0.50/0.25 on MiniLM", "all-MiniLM-L6-v2", (0.25, 0.50, 0.25), 0.0, tune_thr=True)

    # (d) Combined: bge-small + word0.5, bge-small + weights, bge-small + word0.5 + weights
    eval_stack("D. bge-small + word0.5", "BAAI/bge-small-en-v1.5", BASE_WEIGHTS, 0.5, tune_thr=True)
    eval_stack("E. bge-small + weights 0.25/0.5/0.25", "BAAI/bge-small-en-v1.5", (0.25, 0.50, 0.25), 0.0, tune_thr=True)
    eval_stack("F. bge-small + word0.5 + weights", "BAAI/bge-small-en-v1.5", (0.25, 0.50, 0.25), 0.5, tune_thr=True)
    bench_timing("bge-small + word0.5", "BAAI/bge-small-en-v1.5", (0.25, 0.50, 0.25), 0.5)

    print(f"\nStage 2 total runtime: {time.perf_counter() - t0:.2f}s")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--stage", type=int, choices=[1, 2], required=True)
    p.add_argument("--neg-n", type=int, default=200)
    p.add_argument("--pos-cut", type=float, default=None)
    p.add_argument("--oth-cut", type=float, default=None)
    p.add_argument("--C", type=float, default=8.0)
    p.add_argument("--cw", type=str, default="balanced")
    p.add_argument("--thr", type=float, default=0.40)
    args = p.parse_args()
    cw = None if args.cw.lower() == "none" else args.cw
    if args.stage == 1:
        run_stage1()
    else:
        run_stage2(args.neg_n, args.pos_cut, args.oth_cut, args.C, cw, args.thr)


if __name__ == "__main__":
    main()
