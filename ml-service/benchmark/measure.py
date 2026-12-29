"""Measure the shipped classifier on the 1,000-email benchmark.

Uses the settings in config.py and the final labels in private/labels_final.json. Nothing is
tuned here. Results are averaged over several train/test splits as well as 10 random picks of
examples, because a single split can be lucky.

"Distinct" scoring keeps one copy of each email: a repeated email that lands on both sides of
a split is an answer the model has already seen.

Run from ml-service/ (the two sender modes are independent, so they can run side by side):
    python benchmark/measure.py --senders familiar
    python benchmark/measure.py --senders unseen
    python benchmark/measure.py --old-labels # the labels before the review
"""

import argparse
import json
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
from scipy import sparse

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]

import config  # noqa: E402
import label_model  # noqa: E402
from ablation_study import eval_config, make_seed_draws  # noqa: E402
from eval_active_learning import run_sim  # noqa: E402
from eval_label_model import score_metrics, sender_disjoint_split, stratified_split  # noqa: E402

THRESHOLD = config.LABEL_MODEL_THRESHOLD
NEW_SPLITS = range(100, 110)
REVIEW_SPLITS = range(100, 103)


def load(old_labels: bool, distinct: bool) -> dict:
    emails = json.loads((HERE / "frozen_emails2.json").read_text(encoding="utf-8"))
    if not old_labels:
        final = json.loads((HERE / "private" / "labels_final.json").read_text(encoding="utf-8"))
        emails = [{**e, **final[e["id"]]} for e in emails]
    if distinct:
        emails = list({(e["sender"], e["subject"], e["snippet"]): e for e in reversed(emails)}.values())[::-1]
    return prepare(emails)


def prepare(emails: list) -> dict:
    labels = sorted({l for e in emails for l in e["labels"]})
    dense = label_model.embed_dense_fields(emails)
    return {
        "emails": emails,
        "labels": labels,
        "req": np.array([[l in e["labels"] for e in emails] for l in labels]),
        "opt": np.array([[l in e["optional_labels"] for e in emails] for l in labels]),
        "dense": dense,
        "feat": sparse.hstack([sparse.csr_matrix(dense), label_model.build_word_matrix(emails)]).tocsr(),
        "sim": dense @ dense.T,
    }


def split(ds: dict, seed: int, unseen_senders: bool) -> dict:
    n = len(ds["emails"])
    train = round(n * 0.7)
    if unseen_senders:
        ti, hi = sender_disjoint_split(ds["emails"], ds["req"], n - train, seed)
    else:
        ti, hi = stratified_split(ds["req"], ds["labels"], train, seed)
    return {"ti": ti, "hi": hi}


def predict(ds: dict, sp: dict, one_label: bool = False, examples: int = 10) -> list:
    """one_label: the user tracks a single label, so no other label's examples act as negatives."""
    draws = make_seed_draws({"s": sp}, ds["req"], examples, len(ds["labels"]), config.LABEL_MODEL_SAMPLED_NEG_TARGET)["s"]
    other = None if one_label else config.LABEL_MODEL_OTHER_LABEL_COSINE_CUTOFF
    return eval_config(ds, ds["dense"], ds["feat"], ds["sim"], draws, sp["hi"], config.LABEL_MODEL_C,
                       "balanced", config.LABEL_MODEL_NEG_POS_COSINE_CUTOFF, other)


def score(ds: dict, sp: dict, probs: list, rows=slice(None)) -> tuple:
    ms = [score_metrics(p[rows] >= THRESHOLD, ds["req"][rows][:, sp["hi"]], ds["opt"][rows][:, sp["hi"]]) for p in probs]
    return tuple(float(np.mean([m[k] for m in ms])) for k in ("p", "r", "tp", "fp", "fn"))


def show(name: str, results: list) -> None:
    p, r = [x[0] for x in results], [x[1] for x in results]
    print(f"{name:52s} P {np.mean(p):.3f} [{min(p):.3f}-{max(p):.3f}]  R {np.mean(r):.3f} [{min(r):.3f}-{max(r):.3f}]", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--old-labels", action="store_true")
    ap.add_argument("--senders", choices=["familiar", "unseen"], help="default: both")
    args = ap.parse_args()
    old = args.old_labels

    full = load(old, distinct=False)
    sp = split(full, 42, False)
    show("all copies, original split, 10 examples", [score(full, sp, predict(full, sp))])

    ds = load(old, distinct=True)
    print(f"\n{len(ds['emails'])} distinct emails, {len(ds['labels'])} labels; range is across splits")
    enough = ds["req"].sum(axis=1) >= 15
    for kind in [args.senders] if args.senders else ["familiar", "unseen"]:
        unseen, who = kind == "unseen", f"{kind} senders"
        splits = [split(ds, s, unseen) for s in NEW_SPLITS]
        with ThreadPoolExecutor(max_workers=4) as pool:
            probs = list(pool.map(lambda s: predict(ds, s), splits))
            alone = list(pool.map(lambda s: predict(ds, s, True), splits))
        show(f"{who}, 10 examples", [score(ds, s, p) for s, p in zip(splits, probs)])
        show(f"{who}, labels with 15+ distinct emails", [score(ds, s, p, enough) for s, p in zip(splits, probs)])
        show(f"{who}, user tracks one label", [score(ds, s, p) for s, p in zip(splits, alone)])
        review = {}
        for s in REVIEW_SPLITS:
            d = {**ds, "splits": {"s": split(ds, s, unseen)}}
            for answers, pr in run_sim(d, "s", 5, "mix").items():
                review.setdefault(answers, []).append(score(ds, d["splits"]["s"], pr))
        for answers, res in review.items():
            show(f"{who}, 5 examples + {answers} answers per label", res)
        print(f"  {'label':28s} {'emails':>6s} {'P':>6s} {'R':>6s}   (pooled over splits)")
        for i, label in enumerate(ds["labels"]):
            t, f, m = np.sum([score(ds, s, p, slice(i, i + 1))[2:] for s, p in zip(splits, probs)], axis=0)
            precision = f"{t / (t + f):6.3f}" if t + f else "     -"
            print(f"  {label:28s} {ds['req'][i].sum():6d} {precision} {t / (t + m) if t + m else 0:6.3f}")
        print()


if __name__ == "__main__":
    main()
