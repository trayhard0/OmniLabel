"""Would a different language model find more of the right emails?

Compares today's model (all-MiniLM-L6-v2) with bge-small-en-v1.5 on the same splits, examples and questions.
Rules fixed before scoring:
- one candidate, one configuration, nothing tuned. An earlier test (ablation_study.py) kept similarity
  cutoffs chosen for MiniLM, which bge-small's higher similarities make far stricter. Here they are set
  without labels, so each filters the same share of personal email pairs as today, and reused for Enron.
- "gain" is recall at today's precision: the candidate's cutoff is moved until its precision matches.
- adopt only if the average gain over the 8 setups is at least 3 points on the personal inbox AND on Enron,
  and scoring takes at most 1.5 times as long (measure_speed.py with EMBEDDING_MODEL set).

Run from ml-service/ (needs the private emails, and build_enron.py first; about 2 minutes each):
    python benchmark/measure_language_model.py --data personal   # first: it also sets the similarity cutoffs
    python benchmark/measure_language_model.py --data enron
"""

import measure_full_text as T  # first: it limits each worker to one thread

import argparse
import json
import os

import numpy as np

MODELS = {"today": "all-MiniLM-L6-v2", "bge-small": "BAAI/bge-small-en-v1.5"}
CACHE = T.HERE / "private" / "language_model_cache"  # delete it if the emails or features change
STEPS = np.round(np.arange(0.05, 0.951, 0.005), 3)
_mats, _cuts = {}, None


def prepare(data):
    """Saves both models' similarity matrices for the workers to share."""
    CACHE.mkdir(parents=True, exist_ok=True)
    import torch
    import embedder
    import label_model
    from sentence_transformers import SentenceTransformer
    torch.set_num_threads(max(1, (os.cpu_count() or 4) // 2))
    inboxes, meta = T.read_emails(data), {}
    for name, emails in inboxes.items():
        labels = sorted({l for e in emails for l in e["labels"]})
        meta[name] = {"emails": [{"sender": e["sender"]} for e in emails], "labels": labels,
                      "req": np.array([[l in e["labels"] for e in emails] for l in labels]),
                      "opt": np.array([[l in e["optional_labels"] for e in emails] for l in labels])}
    for model, full_name in MODELS.items():
        if all((CACHE / f"{name}_{model}.npy").exists() for name in inboxes):
            continue
        embedder.Embedder._model = SentenceTransformer(full_name)
        for name, emails in inboxes.items():
            dense = label_model.embed_dense_fields(emails)
            words = label_model.build_word_matrix(emails)
            np.save(CACHE / f"{name}_{model}_sim.npy", dense @ dense.T)
            np.save(CACHE / f"{name}_{model}.npy", (dense @ dense.T + (words @ words.T).toarray()).astype(np.float64))
    path = CACHE / "cutoffs.json"
    if data == "personal":
        pairs = {}
        for model in MODELS:
            sim = np.load(CACHE / f"personal_{model}_sim.npy")
            pairs[model] = sim[np.triu_indices(len(sim), 1)]
        cuts = {"today": [T.POS_CUT, T.OTHER_CUT]}
        cuts["bge-small"] = [float(np.quantile(pairs["bge-small"], (pairs["today"] <= c).mean())) for c in cuts["today"]]
        path.write_text(json.dumps(cuts), encoding="utf-8")
        for i, c in enumerate(cuts["today"]):
            print(f"similarity cutoff {c}: passed by {(pairs['today'] > c).mean():.2%} of pairs today, by "
                  f"{(pairs['bge-small'] > c).mean():.1%} with bge-small unless raised to {cuts['bge-small'][i]:.3f}")
    return meta


def matrix(name, kind):
    if (name, kind) not in _mats:
        _mats[name, kind] = np.load(CACHE / f"{name}_{kind}.npy", mmap_mode="r")
    return _mats[name, kind]


def simulate(job):
    """The app's questions: up to 8 rounds of 5, at most 20 per label, one wrong label removed per round."""
    global _cuts
    (name, *_, questions), ti, hi, draws, _ = job
    _cuts = _cuts or json.loads((CACHE / "cutoffs.json").read_text(encoding="utf-8"))
    ds, L, H = T._meta[name], len(T._meta[name]["labels"]), len(hi)
    truth, req, opt = ds["req"] | ds["opt"], ds["req"][:, hi], ds["opt"][:, hi]
    counts, asked, negatives = {}, {}, {}
    for model in MODELS:
        T.POS_CUT, T.OTHER_CUT = _cuts[model]
        sim, G = matrix(name, f"{model}_sim"), matrix(name, model)
        scores, n_asked, n_neg = np.zeros((len(draws), L, H)), 0, []
        for s, (starts, samples) in enumerate(draws):
            for l in range(L):
                pos, neg, done = list(starts[l]), [], set(starts[l])
                other = [g for x in range(L) if x != l for g in starts[x]]
                left = 20 if questions else 0
                for r in range(9):
                    pool = np.array([g for g in ti if g not in done])
                    ex, sm, o = T.negatives(sim, pos, neg, samples[l], other)
                    p = T.fit_score(G, np.r_[pos, ex, o, sm].astype(int), len(pos), np.r_[hi, pool])
                    if r == 0:
                        n_neg.append(len(sm))
                    picked, wrong = [], []
                    if r < 8 and left > 0:
                        picked = T.near_misses(ds, pool, p[H:])[:left]
                        wrong = [int(g) for g, x in zip(pool, p[H:]) if x >= T.CUTOFF and not truth[l, g] and g not in picked][:1]
                    if not picked and not wrong:
                        scores[s, l] = p[:H]
                        break
                    left -= len(picked)
                    n_asked += len(picked)
                    for g in picked:
                        (pos if truth[l, g] else neg).append(g)
                    neg += wrong
                    done.update(picked + wrong)
        hits = [scores >= t for t in STEPS]
        counts[model] = np.array([[(h & req).sum(), (h & ~req & ~opt).sum(), (~h & req).sum()] for h in hits], float)
        asked[model], negatives[model] = n_asked / len(draws) / L, np.mean(n_neg)
    return job[0], {"counts": counts, "asked": asked, "negatives": negatives}


def curve(counts):
    tp, fp, fn = counts.T
    return tp / np.maximum(tp + fp, 1), tp / np.maximum(tp + fn, 1)


def compare(counts):
    """Today's P and R, the candidate's at 0.45, and the candidate's recall at today's precision."""
    i = int(np.argmin(abs(STEPS - T.CUTOFF)))
    (p0, r0), (p1, r1) = curve(counts["today"]), curve(counts["bge-small"])
    j = int(np.argmin(abs(p1 - p0[i])))
    return p0[i], r0[i], p1[i], r1[i], p1[j], r1[j], STEPS[j], 100 * (r1[j] - r0[i])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", choices=["personal", "enron"], default="personal")
    ap.add_argument("--workers", type=int, default=max(1, (os.cpu_count() or 4) // 2))
    a = ap.parse_args()
    meta = prepare(a.data)
    res = T.run(simulate, meta, range(100, 110) if a.data == "personal" else range(100, 105), [False, True], 10, a.workers)
    unit = 1 if a.data == "personal" else 0  # resample splits, or people
    groups = sorted({key[unit] for key, _ in res})
    setups = [runs for *_, runs in T.cells(res)]
    total = lambda runs, chosen: {m: sum(r["counts"][m] for g in chosen for key, r in runs if key[unit] == g) for m in MODELS}
    print(f"\n== {a.data} (precision/recall)\nsenders    k questions  today        bge at 0.45  bge at today's precision  gain   asked        sampled negatives kept")
    for (unseen, k, q, runs) in T.cells(res):
        x = compare(total(runs, groups))
        n, m = ([np.mean([r[f][model] for _, r in runs]) for model in MODELS] for f in ("asked", "negatives"))
        print(f"{'unseen' if unseen else 'familiar':9s}{k:3d} {'up to 20' if q else 'none':>9s}  {x[0]:.3f}/{x[1]:.3f}  {x[2]:.3f}/{x[3]:.3f}"
              f"  {x[4]:.3f}/{x[5]:.3f} (cutoff {x[6]:.3f})  {x[7]:+5.1f}  {n[0]:.0f} -> {n[1]:.0f}     {m[0]:.0f} -> {m[1]:.0f}")
    average = lambda chosen: np.mean([compare(total(runs, chosen))[7] for runs in setups])
    rng = np.random.default_rng(0)
    spread = np.percentile([average(rng.choice(groups, len(groups))) for _ in range(500)], [2.5, 97.5])
    print(f"average gain {average(groups):+.1f} points, 95% range over {'splits' if unit else 'people'} {spread[0]:+.1f} to {spread[1]:+.1f} (needed: +3.0)")


if __name__ == "__main__":
    main()
