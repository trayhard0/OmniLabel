"""Is it worth reading an email's full text only when its preview scores near the cutoff?

Policies compared, all on the same splits and examples:
  preview     what the app does: sender, subject and Gmail's preview
  selective   emails whose preview scores 0.20-0.55 are scored again on the first 800 characters of the
              body, by a second model trained on full text for examples and answers, previews for sampled negatives
  everything  every email is read in full

"Real gain" compares selective with the preview model after moving its cutoff to the same precision, because
any method that simply labels more emails also raises recall. The setting was chosen with --tune (splits
200-205 of the personal inbox) and then frozen. Enron was never used to choose anything.

Needs private/bodies.jsonl (full emails) for the personal inbox and enron/ from build_enron.py.
Run from ml-service/:
    python benchmark/measure_full_text.py --data personal   # about 5 minutes
    python benchmark/measure_full_text.py --data enron      # about 4 minutes
    python benchmark/measure_full_text.py --data personal --accuracy 0.9   # 10% of answers are wrong
    python benchmark/measure_full_text.py --tune            # text lengths, score ranges, ways to train
    python benchmark/measure_full_text.py --ideas           # ideas that need no extra Gmail reads
"""

import os

for _v in ("OMP_NUM_THREADS", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS"):
    os.environ.setdefault(_v, "1")  # the workers are the parallelism

import argparse  # noqa: E402
import html  # noqa: E402
import json  # noqa: E402
import pickle  # noqa: E402
import re  # noqa: E402
import sys  # noqa: E402
from concurrent.futures import ProcessPoolExecutor  # noqa: E402
from pathlib import Path  # noqa: E402

import numpy as np  # noqa: E402
from scipy import sparse  # noqa: E402

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE), str(HERE.parent)]
CACHE = HERE / "private" / "full_text_cache"  # delete it if the emails, labels or features change

CUTOFF, POS_CUT, OTHER_CUT, C = 0.45, 0.45, 0.75, 8.0  # as shipped in config.py
LOW, HIGH, VIEW = 0.20, 0.55, "first800"  # the frozen setting
POLICIES = ("preview", "selective", "everything")
VIEWS = {
    "first200": lambda e: e["body"][:200],
    "first400": lambda e: e["body"][:400],
    "first800": lambda e: e["body"][:800],
    "first1500": lambda e: e["body"][:1500],
    "preview+400": lambda e: e["snippet"] + " " + e["body"][200:600],
}
INVISIBLE = re.compile("[\u200b-\u200f\u034f\u00ad\ufeff\u2060-\u2064\u2007\u061c\u180e]")
_meta, _mats = None, {}


# ---- data ----

def clean(text):
    text = re.sub(r"https?://\S+", " ", INVISIBLE.sub("", html.unescape(text)))
    return re.sub(r"\s+", " ", text).strip()


def body_text(row):
    plain = clean(row["plain"] or "")
    if len(plain) >= 40:
        return plain
    page = re.sub(r"(?is)<(style|script|head|title)\b.*?</\1>", " ", row["html"] or "")
    page = re.sub(r"(?s)<[^>]+>", " ", re.sub(r"(?s)<!--.*?-->", " ", page))
    return clean(page) or plain


def read_emails(data):
    if data == "personal":
        emails = json.loads((HERE / "frozen_emails2.json").read_text(encoding="utf-8"))
        final = json.loads((HERE / "private" / "labels_final.json").read_text(encoding="utf-8"))
        with open(HERE / "private" / "bodies.jsonl", encoding="utf-8") as f:
            bodies = {r["id"]: body_text(r) for r in map(json.loads, f)}
        emails = [{**e, **final[e["id"]], "body": bodies[e["id"]]} for e in emails]
        return {"personal": list({(e["sender"], e["subject"], e["snippet"]): e for e in reversed(emails)}.values())[::-1]}
    emails = json.loads((HERE / "enron" / "enron2500.json").read_text(encoding="utf-8"))
    pool = json.loads((HERE / "enron" / "pool.json").read_text(encoding="utf-8"))
    out = {}
    for person in sorted({e["person"] for e in emails}):
        full = {}
        for m in pool[person]:
            full.setdefault((m["sender"], m["subject"], m["body"][:200]), m["body"])
        out[person] = [{**e, "body": full[e["sender"], e["subject"], e["snippet"]]} for e in emails if e["person"] == person]
    return out


def prepare(data):
    """Saves similarity matrices the workers share, so each worker stays small. Returns the labels."""
    CACHE.mkdir(parents=True, exist_ok=True)
    path = CACHE / f"{data}.pkl"
    if path.exists():
        return pickle.loads(path.read_bytes())
    import torch
    import label_model
    torch.set_num_threads(max(1, (os.cpu_count() or 4) - 4))
    meta = {}
    for name, emails in read_emails(data).items():
        dense = label_model.embed_dense_fields(emails)
        words = label_model.build_word_matrix(emails)
        np.save(CACHE / f"{name}_sim.npy", dense @ dense.T)
        for view in VIEWS if data == "personal" else [VIEW]:
            full = label_model.build_word_matrix([{**e, "snippet": VIEWS[view](e) or e["snippet"]} for e in emails])
            both, d = sparse.vstack([words, full]).tocsr(), np.vstack([dense, dense])
            # rows 0..n-1 hold the preview text, rows n..2n-1 the full text
            np.save(CACHE / f"{name}_{view}.npy", (d @ d.T + (both @ both.T).toarray()).astype(np.float64))
        labels = sorted({l for e in emails for l in e["labels"]})
        meta[name] = {
            "emails": [{"sender": e["sender"], "id": e["id"]} for e in emails], "labels": labels,
            "req": np.array([[l in e["labels"] for e in emails] for l in labels]),
            "opt": np.array([[l in e["optional_labels"] for e in emails] for l in labels]),
        }
    path.write_bytes(pickle.dumps(meta))
    return meta


def matrix(name, kind):
    if (name, kind) not in _mats:
        _mats[name, kind] = np.load(CACHE / f"{name}_{kind}.npy", mmap_mode="r")
    return _mats[name, kind]


# ---- the app's model ----

def fit_score(G, rows, n_pos, test):
    """The app's balanced logistic regression, solved on the similarity matrix with Newton steps.
    About 5 times faster than scikit-learn; 8 of 10,652 decisions differed."""
    rows = np.asarray(rows)
    n = len(rows)
    K = np.asarray(G[np.ix_(rows, rows)])
    y = np.zeros(n)
    y[:n_pos] = 1
    c = C * np.where(y == 1, n / (2 * n_pos), n / (2 * (n - n_pos)))
    a, b, Ka = np.zeros(n), 0.0, np.zeros(n)

    def loss(a, b, Ka):
        f = Ka + b
        return 0.5 * a @ Ka + (c * (np.logaddexp(0, f) - y * f)).sum()

    current = loss(a, b, Ka)
    for _ in range(40):
        f = Ka + b
        p = 1 / (1 + np.exp(-f))
        w = np.maximum(c * p * (1 - p), 1e-9)
        M = K.copy()
        M[np.diag_indices(n)] += 1 / w
        s = np.linalg.solve(M, np.c_[f + c * (y - p) / w, np.ones(n)])
        nb = s[:, 0].sum() / s[:, 1].sum()
        da, db, step = s[:, 0] - nb * s[:, 1] - a, nb - b, 1.0
        Kd = K @ da
        while True:
            new = loss(a + step * da, b + step * db, Ka + step * Kd)
            if new <= current + 1e-10 or step < 1e-6:
                break
            step /= 2
        a, b, Ka = a + step * da, b + step * db, Ka + step * Kd
        if current - new < 1e-7 * max(1, current):
            break
        current = new
    return 1 / (1 + np.exp(-(G[np.ix_(np.asarray(test), rows)] @ a + b)))


def negatives(sim, pos, explicit, sampled, other):
    """Same filters as LabelModel.train: (explicit, sampled, other labels' examples)."""
    explicit = [g for g in explicit if g not in set(pos)]
    seen = set(pos) | set(explicit)
    s = np.array([g for g in sampled if g not in seen], int)
    top = sim[np.ix_(s, pos)].max(1) if len(s) else np.array([])
    kept = s[top <= POS_CUT] if len(s) else s
    if not len(kept) and not explicit:
        kept = s[np.argsort(top)[:10]]
    seen |= set(kept.tolist())
    o = np.array(list(dict.fromkeys(g for g in other if g not in seen)), int)
    return explicit, kept.astype(int), o[sim[np.ix_(o, pos)].max(1) <= OTHER_CUT] if len(o) else o


def near_misses(ds, pool, scores):
    """measure_questions.near_misses at the shipped floor, copied so workers do not load the language model."""
    picked, senders = [], set()
    for i in np.argsort(-scores):
        sender = ds["emails"][pool[i]]["sender"]
        if 0.15 <= scores[i] < CUTOFF and sender not in senders:
            picked.append(int(pool[i]))
            senders.add(sender)
        if len(picked) == 5:
            break
    return picked


# ---- simulations (each call is one split) ----

def init(meta):
    global _meta
    _meta = meta


def simulate(job):
    """Up to 8 rounds of 5 questions, at most 20 per label, and one wrong label removed per round."""
    (name, _, _, _, questions), ti, hi, draws, accuracy = job
    ds, sim, G = _meta[name], matrix(name, "sim"), matrix(name, VIEW)
    n, L, H = len(ds["emails"]), len(ds["labels"]), len(hi)
    truth = ds["req"] | ds["opt"]
    scores = {p: np.zeros((len(draws), L, H), np.float32) for p in POLICIES}
    fetched, one_label, setup, asked = [], [], [], 0
    for s, (starts, samples) in enumerate(draws):
        for policy in POLICIES:
            rng = np.random.default_rng(77 + s)
            read, band = np.zeros(n, bool), np.zeros(H, bool)
            for l in range(L):
                pos, neg, done = list(starts[l]), [], set(starts[l])
                other = [g for x in range(L) if x != l for g in starts[x]]
                left = 20 if questions else 0
                for r in range(9):
                    pool = np.array([g for g in ti if g not in done])
                    test, near = np.r_[hi, pool], None
                    ex, sm, o = negatives(sim, pos, neg, samples[l], other)
                    full = np.r_[pos, ex, o].astype(int)
                    if policy == "everything":
                        p = fit_score(G, np.r_[full, sm] + n, len(pos), test + n)
                    else:
                        p = fit_score(G, np.r_[full, sm], len(pos), test)
                    if policy == "selective":
                        near = (p >= LOW) & (p < HIGH)
                        read[full] = True
                        if questions:
                            read[pool[near[H:]]] = True
                        if near.any():
                            p = np.where(near, fit_score(G, np.r_[full + n, sm], len(pos), test + n), p)
                    picked, wrong = [], []
                    if r < 8 and left > 0:
                        picked = near_misses(ds, pool, p[H:])[:left]
                        wrong = [int(g) for g, x in zip(pool, p[H:]) if x >= CUTOFF and not truth[l, g] and g not in picked][:1]
                    if not picked and not wrong:  # nothing changed, so later rounds would be identical
                        scores[policy][s, l] = p[:H]
                        if near is not None:
                            band |= near[:H]
                            one_label.append(near[:H].mean())
                        break
                    left -= len(picked)
                    asked += len(picked)
                    for g in picked:
                        yes = truth[l, g] ^ (accuracy < 1 and rng.random() > accuracy)
                        (pos if yes else neg).append(g)
                    neg += wrong
                    done.update(picked + wrong)
            if policy == "selective":
                fetched.append(band.mean())
                setup.append(read[ti].mean())
    return job[0], {"hi": hi, "p": scores, "fetched": np.mean(fetched), "one_label": np.mean(one_label),
                    "setup": np.mean(setup), "asked": asked / len(draws) / L / len(POLICIES)}


def simulate_tune(job):
    """old model: preview-trained. mixed: full text for examples only. full: full text for all training email."""
    (name, *_), ti, hi, draws, _ = job
    ds, sim = _meta[name], matrix(name, "sim")
    n, L, H, out = len(ds["emails"]), len(ds["labels"]), len(hi), {}
    for s, (starts, samples) in enumerate(draws):
        for l in range(L):
            pos = starts[l]
            _, sm, o = negatives(sim, pos, [], samples[l], [g for x in range(L) if x != l for g in starts[x]])
            full = np.r_[pos, o].astype(int)
            for view in VIEWS:
                G = matrix(name, view)
                p = fit_score(G, np.r_[full, sm], len(pos), np.r_[hi, hi + n])
                rows = {"preview": p[:H], f"{view}|old model": p[H:],
                        f"{view}|mixed": fit_score(G, np.r_[full + n, sm], len(pos), hi + n),
                        f"{view}|full": fit_score(G, np.r_[full, sm] + n, len(pos), hi + n)}
                for key, v in rows.items():
                    out.setdefault(key, np.zeros((len(draws), L, H), np.float32))[s, l] = v
    return job[0], {"hi": hi, "p": out}


def simulate_ideas(job):
    (name, *_), ti, hi, draws, _ = job
    ds, sim, G = _meta[name], matrix(name, "sim"), matrix(name, VIEW)
    L, H, out = len(ds["labels"]), len(hi), {}
    for s, (starts, samples) in enumerate(draws):
        for l in range(L):
            pos = np.array(starts[l])
            _, sm, o = negatives(sim, starts[l], [], samples[l], [g for x in range(L) if x != l for g in starts[x]])
            pool = np.setdiff1d(ti, np.r_[pos, o].astype(int))
            p = fit_score(G, np.r_[pos, o, sm].astype(int), len(pos), np.r_[hi, pool, sm])
            p_pool, p_sm = p[H:H + len(pool)], p[H + len(pool):]

            def put(key, neg, extra=()):
                v = fit_score(G, np.r_[pos, extra, o, neg].astype(int), len(pos) + len(extra), hi) if len(neg) + len(o) else p[:H]
                out.setdefault(key, np.zeros((len(draws), L, H), np.float32))[s, l] = v

            put("today", sm)
            for x in (0.1, 0.2):
                put(f"drop sampled negatives scoring over {x}", sm[p_sm <= x])
            for floor, most in ((0.8, 10), (0.7, 20)):
                best = np.argsort(-p_pool)[:most]
                add = pool[best[p_pool[best] >= floor]]
                put(f"learn from its own labels over {floor}, up to {most}", np.setdiff1d(sm, add), add)
            put("stricter negative filter (0.35)", sm[sim[np.ix_(sm, pos)].max(1) <= 0.35] if len(sm) else sm)
            put("every unlabeled email as a negative", pool[sim[np.ix_(pool, pos)].max(1) <= POS_CUT])
    return job[0], {"hi": hi, "p": out}


# ---- scoring ----

def answer_key(meta, name, verified=False):
    """verified: rejections that only the body reveals (private/hidden_rejections.json) count as rejections."""
    ds = meta[name]
    req, opt = ds["req"].copy(), ds["opt"].copy()
    if verified:
        ids = set(json.loads((HERE / "private" / "hidden_rejections.json").read_text(encoding="utf-8")))
        hidden = [i for i, e in enumerate(ds["emails"]) if e["id"] in ids]
        r, c = (ds["labels"].index(x) for x in ("application rejections", "application confirmations"))
        req[r, hidden], opt[r, hidden] = True, False
        opt[c, hidden] |= req[c, hidden]
        req[c, hidden] = False
    return req, opt


def pr(meta, runs, hits, rows=slice(None), verified=False):
    total = np.zeros(3)
    for key, r in runs:
        req, opt = (x[:, r["hi"]][rows] for x in answer_key(meta, key[0], verified))
        h = hits(r["p"])[:, rows]
        total += [(h & req).sum(), (h & ~req & ~opt).sum(), (~h & req).sum()]
    tp, fp, fn = total
    return tp / max(tp + fp, 1), tp / max(tp + fn, 1)


def at(policy, cutoff=CUTOFF):
    return lambda p: p[policy] >= cutoff


def moved_cutoff(meta, runs, policy, precision, **kw):
    """The preview model with only its cutoff changed, at the precision closest to the given one."""
    return min((pr(meta, runs, at(policy, t), **kw) for t in np.arange(0.10, 0.70, 0.005)), key=lambda x: abs(x[0] - precision))


def show(x):
    return f"{x[0]:.3f}/{x[1]:.3f}"


def run(fn, meta, splits, questions, draws, workers, accuracy=1.0):
    from eval_active_learning import init_seed_positions
    import measure
    jobs = []
    for name, ds in meta.items():
        ds = {**ds, "sim": None}
        for q in questions:
            for unseen in (False, True):
                for k in (5, 10):
                    for seed in splits:
                        sp = measure.split(ds, seed, unseen)
                        starts = [init_seed_positions(ds, sp["ti"], k, False, s) for s in range(3 if q else draws)]
                        jobs.append(((name, seed, unseen, k, q), sp["ti"], sp["hi"], starts, accuracy))
    with ProcessPoolExecutor(workers, initializer=init, initargs=(meta,)) as ex:
        return list(ex.map(fn, jobs, chunksize=1))


def cells(res):
    for unseen in (False, True):
        for k in (5, 10):
            for q in sorted({key[4] for key, _ in res}):
                yield unseen, k, q, [(key, r) for key, r in res if key[2:] == (unseen, k, q)]


def report(meta, res, personal):
    tables = [("all labels", slice(None), False)]
    if personal:
        r = meta["personal"]["labels"].index("application rejections")
        tables += [("rejections only", [r], False), ("rejections only, body-verified labels", [r], True)]
    for title, rows, verified in tables:
        print(f"\n== {title} (precision/recall)\n{'senders':9s}{'k':>3s} {'questions':>9s}  " + "  ".join(f"{p:>11s}" for p in POLICIES) + "  cutoff moved  real gain")
        for unseen, k, q, runs in cells(res):
            x = {p: pr(meta, runs, at(p), rows, verified) for p in POLICIES}
            m = moved_cutoff(meta, runs, "preview", x["selective"][0], rows=rows, verified=verified)
            print(f"{'unseen' if unseen else 'familiar':9s}{k:3d} {'up to 20' if q else 'none':>9s}  " + "  ".join(show(x[p]) for p in POLICIES)
                  + f"   {show(m)}   {100 * (x['selective'][1] - m[1]):+.1f}")
    print("\n== Gmail units per new email (preview 20, everything 60, selective 20 + 60 x share fetched)")
    for unseen, k, q, runs in cells(res):
        f, o, s, a = (np.mean([r[x] for _, r in runs]) for x in ("fetched", "one_label", "setup", "asked"))
        print(f"{'unseen' if unseen else 'familiar':9s}{k:3d} {'up to 20' if q else 'none':>9s}  all labels {20 + 60 * f:.0f} ({f:.0%} fetched)"
              f"  one label {20 + 60 * o:.1f}  training email fetched {s:.0%}  questions asked {a:.0f}")


def report_tune(meta, res):
    for unseen, k, _, runs in cells(res):
        print(f"\n== {'unseen' if unseen else 'familiar'} senders, {k} examples: preview {show(pr(meta, runs, at('preview')))}")
        for view in VIEWS:
            print(f"  {view:12s} everything in full {show(pr(meta, runs, at(view + '|full')))}")
            for how in ("old model", "mixed", "full"):
                parts = []
                for low, high in ((0.35, 0.55), (0.2, 0.55), (0.2, 0.7), (0.15, 0.45)):
                    def hits(p, a=low, b=high):
                        near = (p["preview"] >= a) & (p["preview"] < b)
                        return np.where(near, p[f"{view}|{how}"], p["preview"]) >= CUTOFF
                    parts.append(f"{low:.2f}-{high:.2f} {show(pr(meta, runs, hits))}")
                print(f"    trained as {how:10s}" + "  ".join(parts))


def report_ideas(meta, res):
    for unseen, k, _, runs in cells(res):
        today = pr(meta, runs, at("today"))
        print(f"\n== {'unseen' if unseen else 'familiar'} senders, {k} examples")
        for name in runs[0][1]["p"]:
            x, m = pr(meta, runs, at(name)), moved_cutoff(meta, runs, name, today[0])
            print(f"  {name:46s} {show(x)}   recall at today's precision {m[1]:.3f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", choices=["personal", "enron"], default="personal")
    ap.add_argument("--tune", action="store_true")
    ap.add_argument("--ideas", action="store_true")
    ap.add_argument("--accuracy", type=float, default=1.0, help="share of yes/no answers that are right")
    ap.add_argument("--workers", type=int, default=max(1, (os.cpu_count() or 4) // 2))
    a = ap.parse_args()
    data = "personal" if a.tune or a.ideas else a.data
    meta = prepare(data)
    if a.tune:
        report_tune(meta, run(simulate_tune, meta, range(200, 206), [False], 10, a.workers))
    elif a.ideas:
        report_ideas(meta, run(simulate_ideas, meta, range(200, 204), [False], 5, a.workers))
    else:
        splits = range(100, 110) if data == "personal" else range(100, 105)
        report(meta, run(simulate, meta, splits, [False, True], 10, a.workers, a.accuracy), data == "personal")


if __name__ == "__main__":
    main()
