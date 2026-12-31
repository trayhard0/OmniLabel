"""Should each label get its own cutoff instead of 0.45?

Simulates users who start with 5 or 10 examples and answer 8 rounds of the app's questions, and
compares rules that pick a label's cutoff from what the app knows about it. The rules are chosen on
tuning splits (and three Enron people) and reported on other splits (and the other four people).

Run from ml-service/ (needs the private emails, and build_enron.py first):
    python benchmark/measure_cutoffs.py                  # the report's tables
    python benchmark/measure_cutoffs.py --tuning         # every rule, on the tuning splits only
    python benchmark/measure_cutoffs.py --quick          # 3 splits and 2 picks; the options below use this
    python benchmark/measure_cutoffs.py --wrong 0.1      # 10% of answers are wrong
    python benchmark/measure_cutoffs.py --one-label      # the user tracks a single label
    python benchmark/measure_cutoffs.py --lookalike      # the examples are near copies of each other
    python benchmark/measure_cutoffs.py --no-removals    # the user never removes a wrong label
    python benchmark/measure_cutoffs.py --live "from answers"   # the rule also decides what gets asked
"""

import argparse
import json
import multiprocessing
import os
import sys
import types
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.preprocessing import StandardScaler

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]
if multiprocessing.parent_process() is not None:
    # Workers get finished embeddings, so do not load the language model (about 500 MB) in each one
    sys.modules["embedder"] = types.SimpleNamespace(get_embedder=None)

import config  # noqa: E402
import measure as M  # noqa: E402
from eval_active_learning import init_seed_positions  # noqa: E402

CUTOFF, FLOOR = M.THRESHOLD, 0.15
ROUNDS, KEPT_ROUNDS = 8, (0, 1, 2, 4, 8)
TUNING_PEOPLE = {"beck-s", "farmer-d", "kaminski-v"}
STEPS = np.round(np.arange(0.15, 0.651, 0.01), 3)
_data = {}


def sigmoid(x):
    return 1 / (1 + np.exp(-np.clip(x, -30, 30)))


def logit(p):
    p = np.clip(p, 1e-3, 1 - 1e-3)
    return np.log(p / (1 - p))


# ---- The app's model, written with dot products so that thousands of trainings are quick ----

def pick_negatives(sim, pos, rejected, sampled, others):
    """The rules of label_model.filter_clean_negatives. A dropped sampled email still counts as seen."""
    neg = [g for g in dict.fromkeys(rejected) if g not in pos]
    seen, n_rejected = set(pos) | set(neg), len(neg)
    sampled = np.array([g for g in sampled if g not in seen], dtype=int)
    kept = []
    if sampled.size:
        closest = sim[np.ix_(sampled, pos)].max(axis=1)
        kept = list(sampled[closest <= config.LABEL_MODEL_NEG_POS_COSINE_CUTOFF])
        if not kept and not neg:
            kept = list(sampled[np.argsort(closest)[:10]])
    seen |= set(sampled.tolist())
    others = np.array([g for g in dict.fromkeys(others) if g not in seen], dtype=int)
    if others.size:
        kept += list(others[sim[np.ix_(others, pos)].max(axis=1) <= config.LABEL_MODEL_OTHER_LABEL_COSINE_CUTOFF])
    return neg + [int(g) for g in kept], n_rejected


def fit(dots, sim, pos, rejected, sampled, others):
    """Balanced logistic regression run to its exact optimum with Newton steps. The app's solver stops
    a little earlier, which moves scores by up to 0.02 in no particular direction.

    Also returns the leave-one-out scores of the examples, the rejections and the other negatives."""
    neg, n_rejected = pick_negatives(sim, pos, rejected, sampled, others)
    rows, n = np.array(list(pos) + neg), len(pos) + len(neg)
    y = (np.arange(n) < len(pos)).astype(float)
    weight = config.LABEL_MODEL_C * np.where(y == 1, n / (2 * len(pos)), n / (2 * len(neg)))
    k = dots[np.ix_(rows, rows)]
    diagonal = np.arange(n)
    system, target = np.ones((n + 1, n + 1)), np.zeros(n + 1)
    system[n, n] = 0

    def loss(a, f):
        return 0.5 * a @ (k @ a) + (weight * np.logaddexp(0, np.where(y == 1, -f, f))).sum()

    def prepare(f):
        p = sigmoid(f)
        v = np.maximum(p * (1 - p), 1e-10)
        system[:n, :n] = k
        system[diagonal, diagonal] += 1 / (weight * v)
        target[:n] = f + (y - p) / v

    alpha, bias, f = np.zeros(n), 0.0, np.zeros(n)
    current = loss(alpha, f)
    for _ in range(50):
        prepare(f)
        step = np.linalg.solve(system, target) - np.append(alpha, bias)
        size = 1.0
        while True:
            a, b = alpha + size * step[:n], bias + size * step[n]
            f_new = k @ a + b
            new = loss(a, f_new)
            if new <= current + 1e-12 or size < 1e-4:
                break
            size /= 2
        settled = abs(current - new) < 1e-9 * max(1, current)
        alpha, bias, f, current = a, b, f_new, new
        if settled:
            break
    prepare(f)
    held_out = sigmoid(target[:n] - alpha / np.diag(np.linalg.inv(system))[:n])
    cut = [len(pos), len(pos) + n_rejected]
    return (rows, alpha, bias), np.split(held_out, cut)


def predict(model, dots, emails):
    rows, alpha, bias = model
    return sigmoid(dots[np.ix_(emails, rows)] @ alpha + bias)


# ---- Rules. Each gets what the app knows about one label and returns its cutoff ----

def from_answers(r, target=0.7, last=None):
    """The lowest cutoff where the answers between it and 0.45 are mostly yes, counting 4 extra that are half yes."""
    answers, cutoff = [(s, yes) for s, yes, kind in r["log"] if kind == "question"], CUTOFF
    for c in STEPS[(STEPS >= 0.2) & (STEPS < CUTOFF)][::-1]:
        yes = [y for s, y in (answers[-last:] if last else answers) if s >= c]
        if len(yes) >= 3:
            if (sum(yes) + 2) / (len(yes) + 4) < target:
                break
            cutoff = c
    return cutoff


def own_examples(r, share):
    """Low enough to find the label's own examples when they are held out."""
    return np.clip(np.quantile(r["held_out"][0], share), 0.25, CUTOFF)


def above_non_examples(r, share):
    """Just above the highest-scoring emails that are not examples."""
    other = r["held_out"][2]
    return np.clip(np.quantile(other, share) + 0.02, 0.2, CUTOFF) if len(other) else CUTOFF


def cross_validated(r, target):
    """The lowest cutoff whose held-out precision on the label's own training emails reaches the target."""
    pos, neg = r["held_out"][0], np.concatenate(r["held_out"][1:])
    for c in STEPS[(STEPS >= 0.2) & (STEPS <= 0.6)]:
        found = (pos >= c).sum()
        if (found + 1) / (found + (neg >= c).sum() + 2) >= target:
            return c
    return 0.6


class Formula:
    """Estimates how likely an email is to belong, from its score and what the app knows about the label."""

    def __init__(self, records):
        x, y = [], []
        for r in records:
            rows, about = (r["scores"] >= 0.1) & ~r["optional"], self.about(r)
            x += [[s, *about] for s in logit(r["scores"][rows])]
            y += list(r["truth"][rows])
        scale = StandardScaler().fit(x)
        model = LogisticRegression(C=0.1, max_iter=2000).fit(scale.transform(x), y)
        self.weights = model.coef_[0] / scale.scale_
        self.bias = model.intercept_[0] - self.weights @ scale.mean_

    @staticmethod
    def about(r):
        own, rejected, other = r["held_out"]
        answers = [yes for _, yes, kind in r["log"] if kind == "question"]
        removed, pool = len(r["log"]) - len(answers), r["pool"]
        labeled = (pool >= CUTOFF).sum()
        return [
            np.log(r["examples"]), np.log1p(r["rejections"]),
            logit(own).mean(), logit(np.sort(own)[len(own) // 4]), (own >= CUTOFF).mean(),
            logit((sum(answers) + 1) / (len(answers) + 2)), np.log1p(len(answers)),
            removed / (1 + labeled + removed), np.log1p(labeled),
            np.log1p(((pool >= 0.25) & (pool < CUTOFF)).sum()),
            logit(np.sort(np.concatenate([rejected, other]))[-3:]).mean(),
        ]

    def cutoff(self, r, target, highest):
        """The score where the estimate reaches the target."""
        known = self.bias + self.weights[1:] @ np.array(self.about(r))
        return np.clip(sigmoid((logit(target) - known) / self.weights[0]), 0.25, highest)


def final_rules(formula):
    return {
        "0.45 (today)": lambda r: CUTOFF,
        "from answers": from_answers,
        "only lower": lambda r: formula.cutoff(r, 0.7, CUTOFF),
        "lower and raise": lambda r: formula.cutoff(r, 0.6, 0.6),
    }


OTHER_RULES = {
    "from answers, 80% yes": lambda r: from_answers(r, 0.8),
    "from last 10 answers": lambda r: from_answers(r, last=10),
    "own examples, lowest quarter": lambda r: own_examples(r, 0.25),
    "own examples, median": lambda r: own_examples(r, 0.5),
    "above 99% of non-examples": lambda r: above_non_examples(r, 0.99),
    "above every non-example": lambda r: above_non_examples(r, 1),
    "cross-validated, 80%": lambda r: cross_validated(r, 0.8),
    "cross-validated, 90%": lambda r: cross_validated(r, 0.9),
}


# ---- Simulation ----

def simulate(job):
    """One user: a record per label and stage, with the test scores and everything a rule may look at."""
    inbox, split_seed, unseen, k, seed, o, formula = job
    ds = _data[inbox]
    dots, sim, truth = ds["dots"], ds["sim"], ds["req"] | ds["opt"]
    senders = [e["sender"] for e in ds["emails"]]
    sp = M.split(ds, split_seed, unseen)
    ti, hi = sp["ti"], sp["hi"]
    starts, samples = init_seed_positions(ds, ti, k, clustered=o.lookalike, seed=seed)
    rng, records = np.random.default_rng(99 + seed), []
    for l in range(len(ds["labels"])):
        pos, neg, done, log = list(starts[l]), [], set(starts[l]), []
        others = [] if o.one_label else [g for i, p in enumerate(starts) if i != l for g in p]
        for r in range(ROUNDS + 1):
            model, held_out = fit(dots, sim, pos, neg, samples[l], others)
            pool = np.array([g for g in ti if g not in done])
            scores = predict(model, dots, pool)
            record = dict(group=("personal" if inbox == "personal" else "enron", unseen, k, r), log=list(log), pool=scores,
                          examples=len(pos), rejections=len(neg), held_out=held_out, scores=predict(model, dots, hi),
                          truth=ds["req"][l, hi], optional=ds["opt"][l, hi])
            cutoff = final_rules(formula)[o.live](record) if o.live else CUTOFF
            record["live"] = cutoff
            if r in KEPT_ROUNDS:
                records.append(record)
            if r == ROUNDS:
                break
            asked, seen = [], set()
            for i in np.argsort(-scores):
                if FLOOR <= scores[i] < cutoff and senders[pool[i]] not in seen and len(asked) < 5:
                    asked.append(i)
                    seen.add(senders[pool[i]])
            for i in asked:
                yes = bool(truth[l, pool[i]]) != (rng.random() < o.wrong)
                log.append((float(scores[i]), yes, "question"))
                (pos if yes else neg).append(int(pool[i]))
            wrong = [i for i in range(len(pool)) if scores[i] >= cutoff and not truth[l, pool[i]]]
            wrong = [] if o.no_removals else wrong[:1]
            for i in wrong:
                log.append((float(scores[i]), False, "removal"))
                neg.append(int(pool[i]))
            done.update(int(pool[i]) for i in asked + wrong)
    return records


def load_inboxes():
    emails = json.loads((HERE / "enron" / "enron2500.json").read_text(encoding="utf-8"))
    inboxes = {"personal": M.load(False, distinct=True)}
    for p in sorted({e["person"] for e in emails}):
        inboxes[p] = M.prepare([e for e in emails if e["person"] == p])
    for ds in inboxes.values():
        feat = ds.pop("feat")
        ds["dots"] = (feat @ feat.T).toarray().astype(np.float64)
    return inboxes


def _init(data):
    _data.update(data)


# ---- Reporting ----

def precision_recall(records, rule):
    tp = fp = fn = 0
    for r in records:
        hit = r["scores"] >= rule(r)
        tp += (hit & r["truth"]).sum()
        fp += (hit & ~r["truth"] & ~r["optional"]).sum()
        fn += (~hit & r["truth"]).sum()
    return tp / max(tp + fp, 1), tp / max(tp + fn, 1)


def show(records, rules):
    groups = {}
    for r in records:
        groups.setdefault(r["group"], []).append(r)
    for inbox in ("personal", "enron"):
        print(f"\n{inbox:36s}" + "".join(f"{n:>30s}" for n in rules))
        for unseen in (False, True):
            for r in (0, ROUNDS):
                for k in (5, 10):
                    rs = groups[inbox, unseen, k, r]
                    asked = np.mean([sum(x[2] == "question" for x in q["log"]) for q in rs])
                    name = f"{'unseen' if unseen else 'familiar'}, {k} examples" + (f" + {asked:.0f} questions" if r else "")
                    print(f"{name:36s}" + "".join(f"{'%.3f / %.3f' % precision_recall(rs, f):>30s}" for f in rules.values()))
    print("\nEmails scoring 0.35 to 0.45 that belong, after 0, 2 and 8 rounds of questions")
    for inbox, unseen, k, r in sorted(groups):
        if r == 0:
            shares = []
            for stage in (0, 2, ROUNDS):
                near = [q["truth"][(q["scores"] >= 0.35) & (q["scores"] < CUTOFF) & ~q["optional"]] for q in groups[inbox, unseen, k, stage]]
                shares.append(f"{np.concatenate(near).mean():.0%}")
            print(f"  {inbox}, {'unseen' if unseen else 'familiar'}, {k} examples: {', '.join(shares)}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tuning", action="store_true")
    ap.add_argument("--quick", action="store_true")
    ap.add_argument("--wrong", type=float, default=0, help="share of answers that are wrong")
    ap.add_argument("--one-label", action="store_true")
    ap.add_argument("--lookalike", action="store_true")
    ap.add_argument("--no-removals", action="store_true")
    ap.add_argument("--live", choices=["from answers", "only lower", "lower and raise"])
    ap.add_argument("--workers", type=int, default=8)
    o = ap.parse_args()
    plain = argparse.Namespace(wrong=0, one_label=False, lookalike=False, no_removals=False, live=None)
    quick = o.quick or o.wrong or o.one_label or o.lookalike or o.no_removals or o.live

    data = load_inboxes()
    os.environ.update(OMP_NUM_THREADS="1", OPENBLAS_NUM_THREADS="1", MKL_NUM_THREADS="1")  # one core per worker
    with ProcessPoolExecutor(o.workers, initializer=_init, initargs=(data,)) as pool:
        def run(inboxes, personal_splits, enron_splits, picks, options, formula=None):
            jobs = [(p, s, u, k, seed, options, formula) for p in inboxes
                    for s in (personal_splits if p == "personal" else enron_splits)
                    for u in (False, True) for k in (5, 10) for seed in range(picks)]
            return [r for records in pool.map(simulate, jobs) for r in records]

        tuning = run(["personal", *sorted(TUNING_PEOPLE)], range(200, 204), range(200, 203), 4, plain)
        formula = Formula(tuning)
        if o.tuning:
            print("The two formula rules were fitted on these splits, so they look better here than they are")
            show(tuning, {**final_rules(formula), **OTHER_RULES})
            return
        inboxes = [p for p in data if p not in TUNING_PEOPLE]
        last = 103 if quick else None
        records = run(inboxes, range(100, last or 110), range(100, last or 105), 2 if quick else 3, o, formula)
    if o.live:
        show(records, {f"{o.live}, live": lambda r: r["live"]})
    else:
        show(records, final_rules(formula))


if __name__ == "__main__":
    main()
