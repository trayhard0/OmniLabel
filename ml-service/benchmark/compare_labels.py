"""Compare two independent label sets for the same emails.

A label can be required, optional (a reasonable person could go either way) or absent.
Only required-vs-absent counts as a disagreement: if either labeler marked the label
optional, both answers are acceptable. Cohen's kappa is reported because most emails lack
any given label, which makes raw agreement look high even for careless labels. The strict
kappa counts optional as absent, which shows how much the optional rule is excusing.

Label files hold private email data and stay in benchmark/private/ (git-ignored).

    python benchmark/compare_labels.py
"""

import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
REQUIRED, OPTIONAL, ABSENT = "required", "optional", "absent"


def state(entry: dict, label: str) -> str:
    if label in entry["labels"]:
        return REQUIRED
    return OPTIONAL if label in entry.get("optional_labels", []) else ABSENT


def compare(a: dict, b: dict, label: str) -> dict:
    both = only_a = only_b = neither = skipped = 0
    conflicts = []
    for eid in a:
        sa, sb = state(a[eid], label), state(b[eid], label)
        if OPTIONAL in (sa, sb):
            skipped += 1
        elif sa == sb:
            both += sa == REQUIRED
            neither += sa == ABSENT
        else:
            only_a += sa == REQUIRED
            only_b += sb == REQUIRED
            conflicts.append(eid)
    n = both + only_a + only_b + neither
    observed = (both + neither) / n
    expected = ((both + only_a) * (both + only_b) + (neither + only_b) * (neither + only_a)) / n**2
    kappa = 1.0 if expected == 1 else (observed - expected) / (1 - expected)
    return {"both": both, "only_a": only_a, "only_b": only_b, "optional": skipped,
            "agreement": observed, "kappa": kappa, "conflicts": conflicts}


def without_optional(entries: dict) -> dict:
    return {eid: {"labels": e["labels"]} for eid, e in entries.items()}


def main() -> None:
    muse = {e["id"]: e for e in json.loads((HERE / "frozen_emails2.json").read_text(encoding="utf-8"))}
    claude = json.loads((HERE / "private" / "labels_claude.json").read_text(encoding="utf-8"))
    assert muse.keys() == claude.keys(), "label sets cover different emails"
    names = lambda d: {l for e in d.values() for l in e["labels"]}
    shared = sorted(names(muse) & names(claude))
    print(f"{'label':28s} {'both':>5s} {'Claude only':>12s} {'Muse only':>10s} {'optional':>9s} {'kappa':>6s} {'strict':>6s}")
    conflicts = {}
    for label in shared:
        r = compare(claude, muse, label)
        strict = compare(without_optional(claude), without_optional(muse), label)["kappa"]
        print(f"{label:28s} {r['both']:5d} {r['only_a']:12d} {r['only_b']:10d} {r['optional']:9d} {r['kappa']:6.3f} {strict:6.3f}")
        for eid in r["conflicts"]:
            conflicts.setdefault(eid, []).append(label)
    print(f"\n{len(conflicts)} of {len(claude)} emails have at least one real disagreement")
    (HERE / "private" / "disagreements.json").write_text(json.dumps(conflicts, indent=1), encoding="utf-8")


if __name__ == "__main__":
    main()
