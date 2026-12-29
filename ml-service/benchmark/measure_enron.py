"""Measure the shipped classifier on 2,500 Enron emails sorted into folders by their owners.

Each person is a separate inbox: the model only sees that person's emails and folders. Nothing
is tuned here. Run build_enron.py first. Results average 5 train/test splits and 10 random
picks of examples.

"Same sender" is the baseline: label an email if any example came from that address, which is
what a basic Gmail filter does.

    python benchmark/measure_enron.py           # about 6 minutes
    python benchmark/measure_enron.py --quick   # one split, for a fast check
"""

import argparse
import json
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]

from ablation_study import make_seed_draws  # noqa: E402
from eval_active_learning import run_sim  # noqa: E402
from measure import THRESHOLD, predict, prepare, split  # noqa: E402

SPLITS = range(100, 105)
REVIEW_SPLITS = range(100, 103)
WORKERS = 10
CONFIGS = ["same sender, 10 examples", "OmniLabel, 5 examples", "OmniLabel, 10 examples", "OmniLabel, all examples (70%)"]


def same_sender(ds: dict, sp: dict) -> list:
    senders = np.array([e["sender"] for e in ds["emails"]])
    draws = make_seed_draws({"s": sp}, ds["req"], 10, len(ds["labels"]), 1)["s"]
    return [np.array([np.isin(senders[sp["hi"]], senders[pos]) for pos, _ in seed], dtype=float) for seed in draws]


def count(ds: dict, sp: dict, probs: list) -> np.ndarray:
    """[label, (tp, fp, fn)] summed over example picks."""
    truth = ds["req"][:, sp["hi"]]
    return sum(np.stack([(q & truth).sum(1), (q & ~truth).sum(1), (~q & truth).sum(1)], axis=1)
               for q in (p >= THRESHOLD for p in probs))


def run(job: tuple) -> tuple:
    person, ds, seed, unseen = job
    sp = split(ds, seed, unseen)
    results = [same_sender(ds, sp)] + [predict(ds, sp, examples=k) for k in (5, 10, 10_000)]
    return person, unseen, np.stack([count(ds, sp, p) for p in results])


def run_review(job: tuple) -> tuple:
    """Quick Review: start from 5 examples, then answer yes/no on 40 suggested emails per folder."""
    person, ds, seed, unseen = job
    sp = split(ds, seed, unseen)
    results = run_sim({**ds, "splits": {"s": sp}}, "s", 5, "mix")
    return unseen, np.stack([count(ds, sp, results[n]).sum(axis=0) for n in (0, 10, 40)])


def pr(c: np.ndarray) -> str:
    tp, fp, fn = c
    return f"P {tp / max(tp + fp, 1):.3f}  R {tp / max(tp + fn, 1):.3f}"


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--quick", action="store_true")
    n_splits = 1 if ap.parse_args().quick else len(SPLITS)
    emails = json.loads((HERE / "enron" / "enron2500.json").read_text(encoding="utf-8"))
    people = sorted({e["person"] for e in emails})
    data = {p: prepare([e for e in emails if e["person"] == p]) for p in people}
    jobs = [(p, data[p], s, u) for u in (False, True) for p in people for s in SPLITS[:n_splits]]
    totals = {}
    with ProcessPoolExecutor(max_workers=WORKERS) as pool:
        for person, unseen, c in pool.map(run, jobs):
            totals[unseen, person] = totals.get((unseen, person), 0) + c

        review = {False: 0, True: 0}
        for unseen, c in pool.map(run_review, [j for j in jobs if j[2] in REVIEW_SPLITS]):
            review[unseen] = review[unseen] + c

    print(f"{len(emails)} emails, {len(people)} people, {sum(len(d['labels']) for d in data.values())} folders")
    for unseen in (False, True):
        print(f"\n== {'unseen' if unseen else 'familiar'} senders, everyone pooled")
        everyone = sum(totals[unseen, p].sum(axis=1) for p in people)
        for i, name in enumerate(CONFIGS):
            print(f"{name:32s} {pr(everyone[i])}")
        for n, c in zip((0, 10, 40), review[unseen]):
            print(f"{f'5 examples + {n} yes/no answers':32s} {pr(c)}")
        print("  by person, 10 examples")
        for p in people:
            print(f"  {p:30s} {pr(totals[unseen, p][2].sum(axis=0))}")
    print("\n== by folder, familiar senders, 10 examples")
    for p in people:
        for j, folder in enumerate(data[p]["labels"]):
            print(f"  {p:12s} {folder:36s} {data[p]['req'][j].sum():4d}  {pr(totals[False, p][2, j])}")


if __name__ == "__main__":
    main()
