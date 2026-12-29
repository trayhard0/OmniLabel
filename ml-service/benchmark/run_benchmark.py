"""Benchmark the classifier against the frozen 250-email set.

For each of the 7 labels, feed all 250 emails through classify_labels (embed once, score every label)
exactly as the app would, using the few-word prompt a user would type.
Compare predicted is_match against the hand-labeled ground truth and
print precision, recall, F1, false positives, false negatives per label,
plus overall micro numbers.

Run from ml-service/ with the venv active:
    python benchmark/run_benchmark.py
"""

import json
import sys
from pathlib import Path

# classifier.py lives one folder up from benchmark/
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

from classifier import classify_labels

LABELS = [
    "job applications",
    "school",
    "appointments",
    "social media notifications",
    "verification codes",
    "promotional emails",
    "job alerts",
]


def main():
    dataset_path = Path(__file__).resolve().parent / "frozen_emails.json"
    emails = json.loads(dataset_path.read_text(encoding="utf-8"))
    print(f"{len(emails)} frozen emails, {len(LABELS)} labels\n")

    total_tp = total_fp = total_fn = total_tn = 0

    results_by_label = classify_labels(LABELS, emails)

    for label in LABELS:
        results = results_by_label[label]

        tp = fp = fn = tn = 0
        for email, result in zip(emails, results):
            truth = label in email["labels"]
            predicted = result["is_match"]
            if truth and predicted:
                tp += 1
            elif not truth and predicted:
                fp += 1
            elif truth and not predicted:
                fn += 1
            else:
                tn += 1

        precision = tp / (tp + fp) if (tp + fp) else 0.0
        recall = tp / (tp + fn) if (tp + fn) else 0.0
        f1 = (
            2 * precision * recall / (precision + recall)
            if (precision + recall)
            else 0.0
        )

        total_tp += tp
        total_fp += fp
        total_fn += fn
        total_tn += tn

        print(
            f"{label:28s} P {precision:.3f}  R {recall:.3f}  F1 {f1:.3f}"
            f"  TP {tp:3d}  FP {fp:3d}  FN {fn:3d}  TN {tn:3d}"
        )

    micro_p = total_tp / (total_tp + total_fp) if (total_tp + total_fp) else 0.0
    micro_r = total_tp / (total_tp + total_fn) if (total_tp + total_fn) else 0.0
    micro_f1 = (
        2 * micro_p * micro_r / (micro_p + micro_r)
        if (micro_p + micro_r)
        else 0.0
    )
    print(
        f"\nOVERALL (micro)              P {micro_p:.3f}  R {micro_r:.3f}"
        f"  F1 {micro_f1:.3f}  TP {total_tp}  FP {total_fp}"
        f"  FN {total_fn}  TN {total_tn}"
    )


if __name__ == "__main__":
    main()
