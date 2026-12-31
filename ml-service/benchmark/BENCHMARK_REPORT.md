# OmniLabel Benchmark Report

## Current Results

The shipped classifier on the 1,000-email inbox, using the reviewed labels in
[LABELING_GUIDE.md](LABELING_GUIDE.md). Repeated emails are removed (886 remain, 16 labels) so the
model is never tested on an email it trained on. The 10-example rows average 10 train/test splits
and the review rows average 3; every split uses 10 random picks of examples.

| Setup | Familiar senders (P / R) | Unseen senders (P / R) |
| --- | --- | --- |
| 10 examples per label | **0.889 / 0.737** | **0.876 / 0.475** |
| 10 examples, user tracks only one label | 0.817 / 0.789 | 0.767 / 0.548 |
| 5 examples per label | 0.929 / 0.548 | 0.932 / 0.260 |
| 5 examples + 40 yes/no answers per label | 0.915 / **0.803** | 0.874 / 0.686 |

- The yes/no answers are simulated from the labels.
- With one label, precision drops because no other label's examples teach the model what to reject.
- Rejections are the weakest large label (familiar senders: 0.462 / 0.509). They read almost exactly like confirmations.
- The earlier labels score 0.868 / 0.698 on the same test (10 examples, familiar senders). The model
  did not change; the labels did, including more emails marked optional.
- Application updates is optional on 312 emails, which flatters its precision.

The review rows (5 examples, with or without answers) use a different solver from the app. In a
spot check the two agreed to within 0.01.

## Second Benchmark: Enron

2,500 emails from seven Enron employees, labeled by the folders they sorted their own mail into
(10 folders each, 70 in all). These are the seven mailboxes used by
[Bekkerman, McCallum and Huang (2004)](https://maroo.cs.umass.edu/pub/web/getpdf.php?id=562). Each person
is a separate inbox. The settings were not changed for this data, and the sampling rules in
`build_enron.py` were fixed before scoring. Averages over 5 splits (review rows: 3), 10 random picks each.

| Setup | Familiar senders (P / R) | Unseen senders (P / R) |
| --- | --- | --- |
| Same-sender rule, 10 examples | 0.431 / 0.447 | cannot work |
| 5 examples per folder | 0.897 / 0.222 | 0.863 / 0.072 |
| **10 examples per folder** | **0.852 / 0.360** | 0.810 / 0.148 |
| 5 examples + 40 yes/no answers per folder | 0.847 / 0.492 | 0.760 / 0.227 |
| All training emails (70%) | 0.782 / 0.701 | 0.640 / 0.432 |

- **Precision carries over, recall does not.** Suggestions stay about 85% correct, but the model finds
  36% of a folder's emails instead of 74% on the personal inbox.
- **Too few examples is a large part of it.** Trained on everything available, recall reaches 0.701.
- **Broad folders are hardest.** A general "logistics" folder (127 emails) has recall 0.045, while the
  automated "schedule_crawler" folder has 0.978.
- Folders are a harsh answer key: an email normally sits in one folder even when it fits two, and
  there are no optional labels. Recall by person ranges from 0.149 to 0.647.
- With about 250 training emails per person, 40 answers cover a sixth of the pool, which helps that row.
- The paper's scores are not comparable: it measures accuracy with far more training email.

## Which Emails to Ask About

The app asks the user about emails it nearly labeled: unlabeled ones scoring from 0.15 up to the 0.45
cutoff, at most 5 at a time, one per sender, and none when nothing qualifies. The earlier rule always
asked 5: the 3 scores closest to the cutoff plus the 2 highest. Simulated from 5 examples through 8
rounds of questions, on 3 splits that were not used to choose 0.15. The user also removes one wrongly
labeled email per round.

| Rule | Questions per label | Answered "yes" | Familiar senders (P / R) | Unseen senders (P / R) |
| --- | ---: | ---: | --- | --- |
| Before any questions | 0 | | 0.943 / 0.537 | 0.931 / 0.228 |
| Always 5 | 40 | 58% | **0.901** / 0.847 | **0.873 / 0.682** |
| **Near misses only** | **22** | 51% | 0.880 / **0.873** | 0.826 / 0.613 |

- For familiar senders, about half the questions find more of the right emails, at 2 points lower precision.
- For unseen senders it ends behind on both, after about half as many questions.
- The removals matter. Without them, precision ends at 0.846 (familiar) and 0.767 (unseen), against
  0.878 and 0.846 for the earlier rule.
- About half of the emails scoring 0.15 to 0.20 truly belong, and 80% of those from 0.35 to 0.45.
  Below 0.05 only 3% do.

### How many questions are enough?

The same simulation, stopping each label once it has asked a set number of questions. OmniLabel often
asks fewer than the limit, because it only asks when an email nearly qualifies.

| Most questions per label | Asked on average | Familiar senders (P / R) | Unseen senders (P / R) | Always 5, familiar (P / R) |
| ---: | ---: | --- | --- | --- |
| 0 | 0 | 0.943 / 0.537 | 0.931 / 0.228 | 0.943 / 0.537 |
| 10 | 8 | 0.901 / 0.761 | 0.846 / 0.528 | 0.908 / 0.708 |
| **20** | **14** | **0.882 / 0.830** | 0.834 / 0.579 | 0.904 / 0.784 |
| 30 | 19 | 0.879 / 0.858 | 0.810 / 0.605 | 0.900 / 0.815 |
| 40 | 22 | 0.880 / 0.873 | 0.826 / 0.613 | 0.901 / 0.847 |

- **Most of the gain comes early.** With at most 20 questions, recall for familiar senders goes from
  54% to 83%. Allowing 40 adds only 4 more points.
- The averages asked are for familiar senders. For unseen senders they are 7, 13, 17 and 21.
- The user also removes about one wrongly labeled email per label by the 20-question limit.

## Speed

Whole requests to the ML service on the author's Windows PC, without Gmail's download time. The app scores
new emails in groups of up to 6. "Back to back" is a large scan. "After a pause" waits 3 seconds before
each group, like a scheduled sync that finds a few new emails.

| Milliseconds per email (median) | Personal, back to back | Personal, after a pause | Enron, back to back | Enron, after a pause |
| --- | ---: | ---: | ---: | ---: |
| 1 email | 34 | 73 | 34 | 76 |
| Group of 5 | 13 | 24 | 17 | 28 |
| **Group of 6** | **13** | **21** | 16 | 30 |
| Group of 10 | 14 | 16 | 22 | 30 |
| Saved emails scored for a new label, groups of 6 | 0.8 | | 0.8 | |

- Grouping matters, but 5 or 6 makes no real difference. The gaps between them are within the noise.
- Embeddings are saved, so a new label can score emails seen before without running the language model.

## Tried and Not Used: Full Email Text

The classifier reads the sender, subject and Gmail's short preview. Replacing the preview words with
the first 400 characters of the body was the best of nine ways to use the full text, chosen on separate splits.

| Test (precision / recall) | Preview | First 400 characters |
| --- | --- | --- |
| Personal inbox, familiar senders | 0.888 / 0.737 | 0.906 / 0.744 |
| Personal inbox, unseen senders | 0.876 / 0.474 | 0.888 / 0.516 |
| Application rejections only, familiar senders | 0.462 / 0.509 | 0.559 / 0.576 |
| Enron, familiar senders (3 splits) | 0.850 / 0.357 | 0.856 / 0.354 |
| Enron, unseen senders (3 splits) | 0.811 / 0.134 | 0.808 / 0.140 |

It was not adopted. The gain is about 2 points of precision on one inbox and none on Enron, while
reading a full message costs three times as much of Gmail's quota (60 units instead of 20).

## Earlier Experiments

Everything below was measured with the earlier labels, and is kept because it is how the settings were chosen.

## Evaluation Protocol

Evaluation runs on two local, uncommitted datasets (`frozen_emails.json` and `frozen_emails2.json`, excluded from git):

- `frozen250`: 250 emails across 7 multi-label categories.
- `frozen1000`: 1,000 emails across 15 labels with `optional_labels` (tagging an optional label is neither a false positive nor a false negative).
- Deterministic 70/30 splits (`SPLIT_SEED=42`):
  - **Familiar**: stratified by rarest positive label.
  - **Sender-disjoint**: zero sender overlap between tuning and holdout pools.
- 10 random seeds (`0..9`) per split.
- Negatives are sampled from the tuning pool excluding only the chosen positives and explicit user rejections (unlabeled true positives can pollute sampled negatives).
- All hyperparameters and threshold selection use **familiar splits only**; sender-disjoint splits are reported untouched.

## Final Model Configuration

Implemented in `ml-service/config.py` and `ml-service/label_model.py`:

- **Embeddings**: `all-MiniLM-L6-v2` with batched encoding and field weights `(0.25, 0.50, 0.25)` for `(sender, subject, snippet)`.
- **Lexical features**: stateless `HashingVectorizer` word 1–2grams (`2^15` bins), weight `0.5`.
- **Negative filtering**: sample up to `200` unlabeled negatives, drop any with max cosine `> 0.45` to a positive, append other labels' user-verified examples with max cosine `<= 0.75`. Explicit user rejections are never filtered.
- **Classifier**: `LogisticRegression(C=8.0, class_weight="balanced")`, single global threshold `0.45`.
- **Warm latency** (an earlier version, see [Speed](#speed) for the current one): `18.0 ms` single email via `/classify-trained` (1 label); `33.6 ms/email` batched across 15 trained labels via `/classify-trained-batch`.

## Summary Results (`k=10` random examples, 10-seed mean)

| Dataset / Split | Precision | Recall | F1 | F0.5 `[min..max]` | Avg FP | Avg FN |
| --- | ---: | ---: | ---: | --- | ---: | ---: |
| `frozen1000 / familiar` | **0.891** | **0.712** | 0.791 | 0.848 `[0.815..0.896]` | 25.8 | 84.4 |
| `frozen1000 / sender-disjoint` | **0.800** | **0.431** | 0.559 | 0.682 `[0.654..0.710]` | 31.9 | 168.0 |
| `frozen250 / familiar` | 0.989 | 0.611 | 0.755 | 0.880 `[0.849..0.908]` | 0.6 | 35.8 |
| `frozen250 / sender-disjoint` | 1.000 | 0.463 | 0.631 | 0.809 `[0.718..0.860]` | 0.0 | 47.8 |

## Scaling Across Initial Examples (`k=3, 5, 10`, 10-seed mean)

| `k` | `frozen250 / familiar` (P/R · F0.5) | `frozen250 / sdisj` (P/R · F0.5) | `frozen1000 / familiar` (P/R · F0.5) | `frozen1000 / sdisj` (P/R · F0.5) |
| ---: | --- | --- | --- | --- |
| 3 | 1.000 / 0.300 · 0.680 | 1.000 / 0.215 · 0.576 | 0.964 / 0.362 · 0.721 | 0.960 / 0.133 · 0.417 |
| 5 | 0.995 / 0.442 · 0.794 | 1.000 / 0.313 · 0.693 | 0.933 / 0.524 · 0.806 | 0.839 / 0.258 · 0.576 |
| 10 | 0.989 / 0.611 · 0.880 | 1.000 / 0.463 · 0.809 | 0.891 / 0.712 · 0.848 | 0.800 / 0.431 · 0.682 |

## Per-Label Breakdown (`frozen1000`, `k=10`, 10-seed mean)

| Label | Familiar pos | Fam P | Fam R | Sdisj pos | Sdisj P | Sdisj R |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| linkedin messages | 14 | 1.000 | 1.000 | 13 | 1.000 | 0.985 |
| social notifications | 20 | 1.000 | 0.710 | 30 | 1.000 | 0.710 |
| job alerts | 74 | 0.996 | 0.784 | 76 | 0.863 | 0.088 |
| promotional emails | 37 | 0.987 | 0.495 | 33 | 0.633 | 0.021 |
| financial aid | 12 | 1.000 | 0.983 | 3 | 1.000 | 0.967 |
| application rejections | 21 | 0.523 | 0.700 | 15 | 0.322 | 0.640 |
| verification codes | 19 | 1.000 | 0.958 | 23 | 0.996 | 0.948 |
| newsletters | 8 | 1.000 | 0.512 | 2 | 0.100 | 0.050 |
| account security | 4 | 0.900 | 0.500 | 2 | 0.000 | 0.000 |
| application confirmations | 55 | 0.860 | 0.740 | 62 | 0.839 | 0.668 |
| events and webinars | 2 | 1.000 | 0.500 | 1 | 0.000 | 0.000 |
| application updates | 19 | 0.794 | 0.295 | 26 | 0.767 | 0.181 |
| work shifts | 3 | 1.000 | 1.000 | 3 | 1.000 | 1.000 |
| assessments and interviews | 3 | 0.367 | 0.333 | 2 | 0.000 | 0.000 |
| school | 2 | 1.000 | 1.000 | 4 | 1.000 | 0.500 |

## Quick Review Active Learning

This tested the earlier question rule, since replaced (see [Which Emails to Ask About](#which-emails-to-ask-about)). It presented 5 unverified candidates per batch: **3 borderline** (smallest `|score - 0.45|`) plus **2 top-scoring**. Each `yes` becomes a confirmed positive and Gmail tag; each `no` becomes an explicit negative rejection.

| Setup (`k=5`, `thr=0.45`, 10-seed mean) | Answers | `frozen250 / familiar` (P/R · F0.5) | `frozen250 / sdisj` (P/R · F0.5) | `frozen1000 / familiar` (P/R · F0.5) | `frozen1000 / sdisj` (P/R · F0.5) |
| --- | ---: | --- | --- | --- | --- |
| Start (before review) | +0 | 0.993 / 0.453 · 0.800 | 1.000 / 0.321 · 0.701 | 0.933 / **0.530** · 0.809 | 0.836 / 0.269 · 0.586 |
| Mix (3 borderline + 2 top) | +10 | 0.990 / 0.613 · 0.880 | 1.000 / 0.451 · 0.802 | 0.918 / 0.672 · 0.855 | 0.842 / 0.376 · 0.672 |
| Mix (3 borderline + 2 top) | +40 | 0.958 / 0.782 · 0.917 | 0.985 / 0.746 · 0.925 | 0.916 / **0.808** · 0.892 | 0.822 / 0.514 · 0.733 |
| Pure borderline | +40 | 0.955 / 0.790 · 0.917 | 0.987 / 0.758 · 0.930 | 0.891 / 0.857 · 0.884 | 0.817 / 0.531 · 0.737 |
| Top-scoring only | +40 | 0.956 / 0.766 · 0.911 | 0.987 / 0.744 · 0.925 | 0.931 / 0.699 · 0.873 | 0.880 / 0.434 · 0.729 |

- On `frozen1000 / familiar`, Quick Review raises recall from **53.0% to 80.8%** (`+27.8 pts`) after 40 answers while keeping precision at `0.916` (`F0.5` `0.809 → 0.892`).
- At `90%` answer accuracy (`+40` answers), the 3-borderline/2-top mix preserves higher `frozen1000` F0.5 (`0.846` familiar, `0.717` sender-disjoint) than pure borderline (`0.830` / `0.711`).

## Limitations

- **Unseen senders**: Cold `k=10` recall drops on broad sender-diverse labels (`job alerts`, `promotional emails`) when no sender from the holdout appears in the initial examples.
- **Fine-grained overlap**: Sub-labels sharing vocabulary (`application rejections`, `application updates`, `assessments and interviews`) account for most false positives until explicit user rejections accumulate.
- **Multi-label cross-negatives**: Using other labels' examples as soft negatives works well on disjoint labels (`frozen1000`) but can include occasional multi-label overlaps on coarser categories (`frozen250`); the `0.75` cosine cutoff limits poisoning without removing hard negatives.
- **Single-user dataset**: The personal-inbox metrics come from one inbox. The Enron benchmark covers seven more people, but only work email from around 2000.

## Reproducing

With private local copies of `frozen_emails.json` and `frozen_emails2.json` in `ml-service/benchmark/`:

```powershell
cd ml-service
# Current results
.\.venv\Scripts\python.exe benchmark\measure.py --senders familiar
.\.venv\Scripts\python.exe benchmark\measure.py --senders unseen
# Which emails to ask about (about 5 minutes; without --report it uses the splits that chose the rule)
.\.venv\Scripts\python.exe benchmark\measure_questions.py --rules mix,0.15 --report --fixes 1
# How many questions are enough (about 4 minutes)
.\.venv\Scripts\python.exe benchmark\measure_questions.py --rules mix,0.15 --report --fixes 1 --limits 10,20,30,40
# Speed (about 2 minutes, with little else running; add --enron to use the public emails)
.\.venv\Scripts\python.exe benchmark\measure_speed.py

# Enron (the first build downloads 443 MB)
.\.venv\Scripts\python.exe benchmark\build_enron.py
.\.venv\Scripts\python.exe benchmark\measure_enron.py
# Earlier experiments
.\.venv\Scripts\python.exe benchmark\eval_label_model.py
.\.venv\Scripts\python.exe benchmark\ablation_study.py --stage 1
.\.venv\Scripts\python.exe benchmark\eval_active_learning.py
```
