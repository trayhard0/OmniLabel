"""Which emails are worth asking the user about?

Simulates a user who starts with a few examples and answers rounds of up to 5 questions.
"mix" is the original rule: the 3 scores closest to the cutoff plus the 2 highest, always 5.
"near X" asks only about unlabeled emails scoring from X up to the cutoff, highest first, one per
sender, and asks fewer (or none) when there are not enough.

Run from ml-service/:
    python benchmark/measure_questions.py            # splits used to choose the rule
    python benchmark/measure_questions.py --report   # splits used for reported results
    python benchmark/measure_questions.py --report --fixes 1   # user also removes 1 wrong email per round
    python benchmark/measure_questions.py --report --fixes 1 --limits 10,20,30,40   # stop after this many questions
"""

import argparse
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]

import measure as M  # noqa: E402
from eval_active_learning import fit_and_score, init_seed_positions, pick_batch  # noqa: E402

CUTOFF = M.THRESHOLD
ROUNDS = 8
SEEDS = range(3)
BANDS = [0, 0.05, 0.1, 0.15, 0.2, 0.25, 0.3, 0.35, 0.45]
_ds = None


def _init(ds):
    global _ds
    _ds = ds


def near_misses(ds, pool, scores, floor):
    picked, senders = [], set()
    for i in np.argsort(-scores):
        sender = ds["emails"][pool[i]]["sender"]
        if floor <= scores[i] < CUTOFF and sender not in senders:
            picked.append(int(pool[i]))
            senders.add(sender)
        if len(picked) == 5:
            break
    return picked


def simulate(args):
    """One user: returns counts [tp, fp, fn] before and after, questions asked, yes answers,
    rounds with no question, band stats, wrong emails removed."""
    split_seed, unseen, rule, seed, k, fixes, limit = args
    ds = _ds
    sp = M.split(ds, split_seed, unseen)
    ti, hi = sp["ti"], sp["hi"]
    truth = ds["req"] | ds["opt"]
    starts, samples = init_seed_positions(ds, ti, k, clustered=False, seed=seed)
    out = np.zeros((2, 3))
    asked = yes = empty = removed = 0
    bands = np.zeros((len(BANDS) - 1, 2))
    for l in range(len(ds["labels"])):
        pos, neg, done = list(starts[l]), [], set(starts[l])
        others = [g for o, p in enumerate(starts) if o != l for g in p]
        left = limit
        for r in range(ROUNDS + 1):
            pool = np.array([g for g in ti if g not in done])
            p_eval, p_pool = fit_and_score(ds["feat"], ds["sim"], pos, neg, samples[l], others, hi, pool)
            last = r == ROUNDS or left == 0
            if r == 0 or last:
                hit, t, o = p_eval >= CUTOFF, ds["req"][l, hi], ds["opt"][l, hi]
                out[int(last)] += [(hit & t).sum(), (hit & ~t & ~o).sum(), (~hit & t).sum()]
            if r == 0:
                for b in range(len(BANDS) - 1):
                    rows = pool[(p_pool >= BANDS[b]) & (p_pool < BANDS[b + 1])]
                    bands[b] += [len(rows), truth[l, rows].sum()]
            if last:
                break
            picked = pick_batch(pool, p_pool, 5, "mix", CUTOFF) if rule == "mix" else near_misses(ds, pool, p_pool, rule)
            picked = picked[:left]
            left -= len(picked)
            asked += len(picked)
            empty += not picked
            for g in picked:
                yes += truth[l, g]
                (pos if truth[l, g] else neg).append(g)
            wrong = [int(g) for g, s in zip(pool, p_pool) if s >= CUTOFF and not truth[l, g] and g not in picked][:fixes]
            neg += wrong
            removed += len(wrong)
            done.update(picked + wrong)
    return out, asked, yes, empty, bands, removed


def pr(c):
    return f"{c[0] / (c[0] + c[1]):.3f}/{c[0] / (c[0] + c[2]):.3f}"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--report", action="store_true")
    ap.add_argument("--fixes", type=int, default=0)
    ap.add_argument("--rules", default="mix,0.05,0.15,0.25")
    ap.add_argument("--start", type=int, default=5, help="examples the user begins with")
    ap.add_argument("--limits", default=str(5 * ROUNDS), help="most questions per label, for example 10,20,30,40")
    a = ap.parse_args()
    ds = M.load(False, distinct=True)
    splits = range(100, 103) if a.report else range(200, 202)
    rules = [r if r == "mix" else float(r) for r in a.rules.split(",")]
    limits = [int(n) for n in a.limits.split(",")]
    if min(limits) < 1:
        ap.error("--limits must be 1 or more")
    keys = [(u, k, r, m) for u in (False, True) for k in (a.start,) for r in rules for m in limits]
    jobs = [(s, u, r, seed, k, a.fixes, m) for u, k, r, m in keys for s in splits for seed in SEEDS]
    n = len(splits) * len(SEEDS)
    with ProcessPoolExecutor(12, initializer=_init, initargs=(ds,)) as ex:
        res = list(ex.map(simulate, jobs, chunksize=1))
    print(f"{'senders':9s}{'start':>6s} {'rule':>9s}{'limit':>7s}  before P/R    after P/R     questions/label  yes   rounds with none  removed/label")
    runs = n * len(ds["labels"])
    for i, (u, k, r, m) in enumerate(keys):
        part = res[i * n:(i + 1) * n]
        c = sum(x[0] for x in part)
        q, y, e, w = (sum(x[j] for x in part) for j in (1, 2, 3, 5))
        name = r if r == "mix" else f"near {r}"
        print(f"{'unseen' if u else 'familiar':9s}{k:6d} {name:>9s}{m:7d}  {pr(c[0])}   {pr(c[1])}   {q / runs:10.1f}   {y / max(q, 1):8.0%}   {e / (runs * ROUNDS):8.0%}   {w / runs:12.1f}")
    b = sum(x[4] for x, j in zip(res, jobs) if j[2] == rules[0] and not j[1] and j[6] == limits[0])
    print(f"\nUnlabeled emails after {a.start} examples, familiar senders: how many truly belong?")
    for i in range(len(BANDS) - 1):
        print(f"  score {BANDS[i]:.2f}-{BANDS[i + 1]:.2f}: {b[i, 0] / (n * len(ds['labels'])):7.1f} emails per label, {b[i, 1] / max(b[i, 0], 1):4.0%} belong")


if __name__ == "__main__":
    main()
