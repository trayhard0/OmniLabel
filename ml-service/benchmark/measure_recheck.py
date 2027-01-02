"""How low must a score drop before a re-check suggests taking a label off an email?

Simulates users whose mail arrives while they answer questions. OmniLabel labels each email once, when it
arrives, with the model it has at that moment. A re-check scores everything again with the newest model and
suggests adding emails at or above the 0.45 cutoff and removing labeled ones below a lower "removal bar".
Examples, confirmed emails and rejected emails are never suggested.

The rule set before scoring was the highest bar where at least 3 in 4 suggested removals are right, on the
personal inbox and on Enron. On the tuning splits (and three Enron people) that gave 0.15, which suggests almost
nothing, so 0.30 was chosen instead, before looking at the other splits (and the other four people).

Run from ml-service/ (needs the private emails, and build_enron.py first):
    python benchmark/measure_recheck.py --tuning --once  # choose the bar
    python benchmark/measure_recheck.py                  # the report's tables
    python benchmark/measure_recheck.py --once --no-removals    # the user never removes a wrong label by hand
    python benchmark/measure_recheck.py --once --wrong 0.1      # 10% of the user's answers are wrong
    python benchmark/measure_recheck.py --careless       # users who do not read the list
"""

import argparse
import os
from concurrent.futures import ProcessPoolExecutor

import numpy as np

import measure_cutoffs as C  # first: it keeps the language model out of the workers
import measure as M
from eval_active_learning import init_seed_positions

CUTOFF, ROUNDS, STAGES = C.CUTOFF, C.ROUNDS, (2, 4, 8)
BARS = [0.10, 0.15, 0.20, 0.25, 0.30, 0.35, 0.40, 0.45]
REPEATED_BARS = [0.30, 0.45]
NEGATIVES = C.config.LABEL_MODEL_SAMPLED_NEG_TARGET
ADD_ONLY = 0.0
HABITS = ["accepts all", "unticks mistakes", "unticks everything", "unticks half at random",
          "removals unticked: reads the list", "removals unticked: clicks Apply", "removals unticked: unticks everything"]


def respond(habit, drop, take, belongs, careless):
    """What one user does with the list: emails to unlabel and label, then emails learned as yes and as no.
    Every box starts ticked, except that removals start unticked when the habit says so."""
    nothing = set()
    if habit == "accepts all":
        return drop, take, nothing, nothing
    if habit == "unticks mistakes":
        keep, leave = {e for e in drop if belongs[e]}, {e for e in take if not belongs[e]}
    elif habit == "unticks everything":
        keep, leave = drop, take
    elif habit == "unticks half at random":
        keep, leave = ({e for e in sorted(x) if careless.random() < 0.5} for x in (drop, take))
    elif habit == "removals unticked: reads the list":  # ticking a removal is an answer, leaving it is not
        gone, leave = {e for e in drop if not belongs[e]}, {e for e in take if not belongs[e]}
        return gone, take - leave, nothing, gone | leave
    elif habit == "removals unticked: clicks Apply":
        return nothing, take, nothing, nothing
    elif habit == "removals unticked: unticks everything":
        return nothing, nothing, nothing, take
    return drop - keep, take - leave, keep, leave


def simulate(job):
    """One user. bar None: never re-checks. Otherwise re-checks after the given rounds of questions and behaves
    in one of the ways in respond()."""
    inbox, split_seed, k, seed, bar, habit, when, o = job
    ds = C._data[inbox]
    dots, sim = ds["dots"], ds["sim"]
    senders = [e["sender"] for e in ds["emails"]]
    ti = M.split(ds, split_seed, False)["ti"]
    starts, _ = init_seed_positions(ds, ti, k, clustered=False, seed=seed)
    rng = np.random.default_rng(99 + seed)
    careless = np.random.default_rng(7 + seed)
    records, ends = [], []
    for l in range(len(ds["labels"])):
        req, belongs = ds["req"][l], ds["req"][l] | ds["opt"][l]
        optional = ds["opt"][l]
        # Half the mail is there at the start and the rest arrives evenly over the rounds
        order = rng.permutation([g for g in ti if g not in starts[l]])
        arrives = np.array_split(order[len(order) // 2:], ROUNDS)
        here = list(order[:len(order) // 2])
        shuffled = {int(g): i for i, g in enumerate(rng.permutation(ti))}
        others = [g for i, p in enumerate(starts) if i != l for g in p]
        yes, no, labeled = list(starts[l]), [], set()  # labeled: by OmniLabel, not confirmed
        added, removed, changes, reversals = set(), set(), 0, 0

        def train():
            skip = labeled | set(yes) | set(no)
            unlabeled = sorted((int(g) for g in here if g not in skip), key=shuffled.get)
            model, _ = C.fit(dots, sim, yes, no, unlabeled[:NEGATIVES], [g for g in others if g not in skip])
            return model

        def scored(emails):
            emails = np.array(sorted(int(g) for g in emails), dtype=int)
            return emails, C.predict(model, dots, emails) if len(emails) else np.zeros(0)

        def unlabeled_now():
            return set(map(int, here)) - labeled - set(yes) - set(no)

        def answer(g):
            return bool(belongs[g]) != (rng.random() < o.wrong)

        model = train()
        g, s = scored(unlabeled_now())
        labeled |= set(g[s >= CUTOFF].tolist())
        for r in range(1, ROUNDS + 1):
            # Questions about near misses, and one wrong label removed by hand
            g, s = scored(unlabeled_now())
            asked, seen = [], set()
            for i in np.argsort(-s):
                if C.FLOOR <= s[i] < CUTOFF and senders[g[i]] not in seen and len(asked) < 5:
                    asked.append(int(g[i]))
                    seen.add(senders[g[i]])
            for e in asked:
                (yes if answer(e) else no).append(e)
            wrong = [] if o.no_removals else sorted((e for e in labeled if not belongs[e]), key=shuffled.get)[:1]
            no += wrong
            labeled -= set(wrong)
            model = train()
            # New mail
            here += list(arrives[r - 1])
            g, s = scored(int(e) for e in arrives[r - 1])
            labeled |= set(g[s >= CUTOFF].tolist())

            (lg, ls), (ug, us) = scored(labeled), scored(unlabeled_now())
            if bar is None:
                if r in STAGES:
                    up = us >= CUTOFF
                    records.append((r, ls, req[lg], optional[lg], req[ug[up]], optional[ug[up]]))
                continue
            if r not in when:
                continue
            drop, take = set(lg[ls < bar].tolist()), set(ug[us >= CUTOFF].tolist())
            changes += len(drop) + len(take)
            reversals += len(drop & added) + len(take & removed)
            drop, take, new_yes, new_no = respond(habit, drop, take, belongs, careless)
            yes += sorted(new_yes)
            no += sorted(new_no)
            labeled = ((labeled - drop) | take) - new_yes
            added, removed = (added | take) - drop, (removed | drop) - take
            if new_yes or new_no:
                model = train()
        now = np.zeros(len(req), dtype=bool)
        now[list(labeled | set(yes))] = True
        mine = np.isin(np.arange(len(req)), ti)
        ends.append([(now & req).sum(), (now & ~belongs).sum(), (~now & req & mine).sum(), changes, reversals])
    return "personal" if inbox == "personal" else "enron", bar, (habit, when), split_seed, records, np.sum(ends, axis=0), len(ends)


def one_recheck(results, stages=STAGES):
    for where in ("personal", "enron"):
        runs = [x for x in results if x[0] == where and x[1] is None]
        rec = [r for x in runs for r in x[4] if r[0] in stages]
        n = len(rec)
        s, t, opt = (np.concatenate([r[i] for r in rec]) for i in (1, 2, 3))
        bad, good = ~t & ~opt, t
        up_t, up_o = (np.concatenate([r[i] for r in rec]) for i in (4, 5))
        print(f"\n{where}, one re-check after {'/'.join(map(str, stages))} rounds: {bad.sum() / n:.2f} wrong and "
              f"{good.sum() / n:.1f} right labels not yet confirmed, per label")
        print(f"  additions: {(~up_o).sum() / n:.2f} per label, {up_t.sum() / max((~up_o).sum(), 1):.0%} right")
        print("  removal bar  suggested (per label)   right   wrong labels caught   right labels suggested")
        for b in BARS:
            d = s < b
            w, g = (d & bad).sum(), (d & good).sum()
            print(f"  {b:11.2f} {w + g:10d} ({(w + g) / n:.2f})    {w / max(w + g, 1):6.0%} {w / max(bad.sum(), 1):21.0%} {g / max(good.sum(), 1):24.1%}")


def many_rechecks(results):
    for where in ("personal", "enron"):
        tested = {x[3] for x in results if x[0] == where and x[1] is not None}  # compare on the same splits
        print(f"\n{where}, re-checks after each of {ROUNDS} rounds, or once: the label's emails at the end")
        print(f"  {'':66s}{'precision / recall':>20s}{'changes/label':>15s}{'reversed':>10s}")
        for bar, how in sorted({(x[1], x[2]) for x in results}, key=lambda p: (p[0] is not None, p[1][1][::-1], p[1][0], p[0] or 0)):
            xs = [x for x in results if x[0] == where and x[1:3] == (bar, how) and x[3] in tested]
            tp, fp, fn, changes, back = sum(x[5] for x in xs)
            name = "never re-checks" if bar is None else ("additions only" if bar == ADD_ONLY else f"bar {bar:.2f}")
            name += "" if bar is None else f", {how[0]}" + (f", once (round {how[1][0]})" if len(how[1]) == 1 else "")
            print(f"  {name:66s}{f'{tp / (tp + fp):.3f} / {tp / (tp + fn):.3f}':>20s}"
                  f"{changes / sum(x[6] for x in xs):15.1f}{back / max(changes, 1):10.1%}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tuning", action="store_true")
    ap.add_argument("--once", action="store_true", help="only the single re-check, which is much quicker")
    ap.add_argument("--careless", action="store_true", help="users who do not read the list, with removals ticked or not")
    ap.add_argument("--no-removals", action="store_true")
    ap.add_argument("--wrong", type=float, default=0, help="share of answers to questions that are wrong")
    ap.add_argument("--workers", type=int, default=12)
    o = ap.parse_args()
    data = C.load_inboxes()
    os.environ.update(OMP_NUM_THREADS="1", OPENBLAS_NUM_THREADS="1", MKL_NUM_THREADS="1")  # one core per worker
    people = [p for p in data if p != "personal" and (p in C.TUNING_PEOPLE) == o.tuning]
    splits = {"personal": range(200, 204) if o.tuning else range(100, 110)}
    every = tuple(range(1, ROUNDS + 1))
    never = (None, "", every)
    if o.careless:
        policies = [never] + [(0.30, h, w) for h in HABITS for w in (every, (4,))]
    else:
        policies = [never] + [(b, h, every) for h in HABITS[:2] for b in [ADD_ONLY, *REPEATED_BARS]]
    if o.once:
        policies = policies[:1]
    jobs = [(p, s, k, seed, *policy, o) for p in ["personal", *people]
            for s in splits.get(p, range(200, 203) if o.tuning else range(100, 105))
            for k in (5, 10) for seed in range(3) for policy in policies
            if policy[0] is None or s % 100 < (5 if p == "personal" else 3)]  # repeated re-checks are slow
    with ProcessPoolExecutor(o.workers, initializer=C._init, initargs=(data,)) as pool:
        results = list(pool.map(simulate, jobs, chunksize=2))
    if not o.careless:
        one_recheck(results)
    for stage in () if o.careless else STAGES:
        one_recheck(results, (stage,))
    if not o.once:
        many_rechecks(results)


if __name__ == "__main__":
    main()
