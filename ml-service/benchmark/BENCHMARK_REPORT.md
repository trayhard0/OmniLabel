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

## Re-checking Emails It Already Labeled

OmniLabel scores an email once, when it arrives. Later answers change the model but not the labels it already
gave. A re-check scores everything again and suggests two kinds of change: adding emails that now reach the 0.45
cutoff, and removing labeled ones that fell below a lower "removal bar". The question was how low that bar should be.

**Result: suggest a removal below 0.30. But adding emails is where nearly all of the benefit is. Most wrong labels
keep a high score, so no bar finds many of them.**

The simulated user starts with 5 or 10 examples and has half their mail. The rest arrives over 8 rounds of the
app's questions, and they remove one wrong label per round. As in the app, labeled emails are never used as
negatives but unlabeled ones are, so taking a label off can push that email's score down further. Emails the
user picked, confirmed or rejected are never suggested, and optional labels are not counted.

**Choosing the bar** (personal splits 200-203 and three Enron people, one re-check after 2, 4 or 8 rounds):

| Removal bar | Personal: right | Wrong labels caught | Right labels suggested | Enron: right | Wrong labels caught | Right labels suggested |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 0.15 | 100% of 16 | 1% | 0.0% | 83% of 6 | 1% | 0.0% |
| 0.20 | 100% of 41 | 3% | 0.0% | 71% of 14 | 2% | 0.1% |
| 0.25 | 97% of 79 | 6% | 0.0% | 67% of 30 | 5% | 0.1% |
| **0.30** | **95% of 124** | 9% | 0.0% | **67% of 46** | 7% | 0.2% |
| 0.35 | 92% of 197 | 14% | 0.1% | 52% of 85 | 10% | 0.6% |
| 0.40 | 85% of 320 | 21% | 0.3% | 42% of 167 | 16% | 1.5% |
| 0.45 | 77% of 457 | 28% | 0.6% | 31% of 293 | 21% | 3.0% |

The rule set beforehand was the highest bar where at least 3 in 4 suggested removals are right on both. That is
0.15, based on 6 Enron suggestions, and it would suggest almost nothing. **So 0.30 is a judgment call, not what the
rule picked.** It was chosen before the test below, because the user sees every suggestion first, and above it
Enron drops to about half right.

**Testing it** (personal splits 100-109 and the other four Enron people):

| Removal bar | Personal: right | Wrong labels caught | Right labels suggested | Enron: right | Wrong labels caught | Right labels suggested |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 0.25 | 97% of 140 | 5% | 0.0% | 100% of 4 | 1% | 0.0% |
| **0.30** | **95% of 256** | 8% | 0.0% | **62% of 16** | 3% | 0.0% |
| 0.35 | 91% of 425 | 13% | 0.1% | 39% of 44 | 5% | 0.2% |
| 0.45 | 77% of 928 | 24% | 0.4% | 18% of 284 | 14% | 1.5% |

- **Removals are rare.** At 0.30 that is about 1 suggestion for every 11 labels on the personal inbox, and far
  fewer on Enron. The Enron percentages rest on very few emails.
- **Additions are common.** The same re-check suggests 2.6 emails per label on the personal inbox (73% right) and
  0.5 on Enron (85% right).
- **Harder conditions.** If the user never removes wrong labels by hand, suggested removals at 0.30 are 97% right
  (personal) and 89% (Enron). If 10% of their answers are wrong, 93% and 53%, and additions fall to 63% and 77%.

**Re-checking after every round** (personal splits 100-104 and 3 Enron splits). Precision and recall cover all the mail
in the label at the end, including emails the user picked or confirmed, so they are not comparable with the tables above.
"Reversed" is the share of suggestions that undo an earlier re-check.

| | Personal (P / R) | Reversed | Enron (P / R) | Reversed |
| --- | --- | ---: | --- | ---: |
| Never re-checks | 0.972 / 0.896 | | 0.995 / 0.683 | |
| Additions only, accepts all | 0.946 / 0.956 | 0.0% | 0.993 / 0.710 | 0.0% |
| Removal bar 0.30, accepts all | 0.955 / 0.956 | 1.7% | 0.993 / 0.710 | 0.3% |
| Removal bar 0.45, accepts all | 0.964 / 0.953 | 6.8% | 0.994 / 0.706 | 5.4% |
| **Removal bar 0.30, unticks mistakes** | **0.983 / 0.955** | 0.2% | **0.995 / 0.708** | 0.3% |
| Removal bar 0.45, unticks mistakes | 0.987 / 0.958 | 3.2% | 0.995 / 0.710 | 5.1% |

- **Reading the list pays off.** Each unticked mistake counts as a yes or no answer. Accepting everything trades a
  little precision for recall, while unticking mistakes gives the same recall without losing precision.
- On Enron the gain is smaller (2.5 points of recall), because fewer emails are suggested.
- A gap between the two bars keeps emails from going back and forth. With both at 0.45, reversals are at least
  4 times as common.

**What if the user does not read the list?** Removal bar 0.30, same splits, re-checking after every round and behaving
the same way each time. "Removals unticked" means the user has to tick a removal for it to happen.

| User | Personal (P / R) | Enron (P / R) |
| --- | --- | --- |
| Never re-checks | 0.972 / 0.896 | 0.995 / 0.683 |
| Reads the list, everything ticked | 0.983 / 0.955 | 0.995 / 0.708 |
| **Reads the list, removals unticked** | **0.983 / 0.954** | **0.996 / 0.708** |
| Clicks Apply without reading, everything ticked | 0.955 / 0.956 | 0.993 / 0.710 |
| Clicks Apply without reading, removals unticked | 0.946 / 0.956 | 0.993 / 0.710 |
| Unticks half at random | 0.964 / 0.923 | 0.994 / 0.692 |
| Unticks everything, and the app learns from it | 0.976 / 0.886 | 0.995 / 0.671 |

- **More than half of the missed emails are found.** On the personal inbox, someone who reads the list (removals
  unticked, the design chosen for the app) goes from missing 10.4% of the right emails to 4.6%. On Enron it is 31.7% to 29.2%.
- **The worst habit is mild.** Unticking everything costs 1.0 to 1.2 points of recall, mostly because right emails are
  turned down for good. Doing it once, after round 4, costs 0.5 to 0.6. If nothing ticked means nothing learned, the
  result is the same as never re-checking.
- **Leaving removals unticked costs little.** A careless user ends 0.9 points of precision lower on the personal inbox,
  and someone who reads the list ends in the same place. In return, no label is ever removed unread.

The answers are simulated, and the unticking user catches every mistake, which real users will not.
`measure_recheck.py` reproduces everything in this section.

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

### Reading the full text only near the cutoff

The obvious fix for the quota is to read the full text only when the preview leaves the model unsure. An
email whose preview scores 0.20 to 0.55 is scored again on the first 800 characters of its body. That needs
a second model per label, trained on the full text of the examples and answers and on the previews of the
sampled negatives. The cutoff stays at 0.45. This was chosen on splits 200-205 of the personal inbox and then
frozen. Enron was not used to choose anything.

**Result: a small gain on the personal inbox, close to none on Enron, and a large one for rejections. Not adopted.**

"Real gain" is recall in points against today's model with its cutoff moved to the same precision. Labeling
more emails always raises recall, so a plain before-and-after comparison would flatter the idea. Questions
follow the app's rule, up to 20 per label, with one wrong label removed per round. Personal results use 10
splits and Enron 5, with 10 random picks of examples (3 with questions).

| Personal inbox (P / R) | Preview (today) | Selective | Everything in full | Real gain |
| --- | --- | --- | --- | ---: |
| Familiar, 5 examples | 0.930 / 0.544 | 0.931 / 0.585 | 0.947 / 0.557 | **+4.5** |
| Familiar, 10 examples | 0.888 / 0.737 | 0.887 / 0.772 | 0.903 / 0.746 | **+3.2** |
| Familiar, 5 examples + questions | 0.902 / 0.843 | 0.883 / 0.865 | 0.906 / 0.850 | +1.1 |
| Familiar, 10 examples + questions | 0.895 / 0.891 | 0.888 / 0.913 | 0.906 / 0.904 | +1.5 |
| Unseen, 5 examples | 0.931 / 0.303 | 0.916 / 0.357 | 0.918 / 0.337 | +2.7 |
| Unseen, 10 examples | 0.875 / 0.472 | 0.868 / 0.548 | 0.875 / 0.533 | **+6.2** |
| Unseen, 5 examples + questions | 0.818 / 0.594 | 0.824 / 0.633 | 0.834 / 0.613 | **+4.5** |
| Unseen, 10 examples + questions | 0.844 / 0.671 | 0.838 / 0.713 | 0.849 / 0.706 | +3.6 |

| Enron (P / R) | Preview (today) | Selective | Everything in full | Real gain |
| --- | --- | --- | --- | ---: |
| Familiar, 5 examples | 0.896 / 0.223 | 0.896 / 0.233 | 0.908 / 0.222 | +1.1 |
| Familiar, 10 examples | 0.852 / 0.360 | 0.835 / 0.384 | 0.857 / 0.361 | +0.3 |
| Familiar, 5 examples + questions | 0.886 / 0.389 | 0.884 / 0.408 | 0.894 / 0.397 | +1.7 |
| Familiar, 10 examples + questions | 0.861 / 0.478 | 0.847 / 0.507 | 0.860 / 0.484 | +0.7 |
| Unseen, 5 examples | 0.862 / 0.072 | 0.855 / 0.090 | 0.866 / 0.082 | +0.8 |
| Unseen, 10 examples | 0.811 / 0.148 | 0.766 / 0.179 | 0.806 / 0.161 | 0.0 |
| Unseen, 5 examples + questions | 0.817 / 0.164 | 0.808 / 0.194 | 0.824 / 0.183 | +1.7 |
| Unseen, 10 examples + questions | 0.781 / 0.233 | 0.747 / 0.275 | 0.775 / 0.260 | +0.1 |

- **Precision is not fully protected.** It fell by up to 1.9 points on the personal inbox and 4.5 on Enron.
- **Questions matter far more.** From 5 examples, familiar senders, they take recall from 0.544 to 0.843.
- If a simulated user gets 10% of answers wrong, the real gain is still 1.2 to 3.8 points, with precision at
  most 1 point lower than the preview's.

**Rejections** (personal inbox, precision / recall). The benchmark's labels were assigned from previews. In 20
of the 81 real rejections the bad news only comes later in the email, and those were marked optional or as
confirmations. The last two columns count them as rejections, after reading the matching passage in each one.

| Rejections only | Preview | Selective | Preview, body-verified | Selective, body-verified |
| --- | --- | --- | --- | --- |
| Familiar, 5 examples | 0.515 / 0.176 | 0.595 / 0.260 | 0.545 / 0.149 | 0.637 / 0.234 |
| Familiar, 10 examples | 0.460 / 0.512 | **0.516 / 0.639** | 0.507 / 0.464 | **0.577 / 0.613** |
| Familiar, 5 examples + questions | 0.617 / 0.570 | 0.596 / 0.756 | 0.669 / 0.536 | 0.659 / 0.743 |
| Familiar, 10 examples + questions | 0.563 / 0.687 | 0.574 / 0.822 | 0.625 / 0.668 | 0.642 / 0.815 |
| Unseen, 5 examples | 0.546 / 0.157 | 0.638 / 0.254 | 0.589 / 0.130 | 0.697 / 0.230 |
| Unseen, 10 examples | 0.498 / 0.452 | 0.573 / 0.606 | 0.559 / 0.399 | 0.647 / 0.569 |
| Unseen, 5 examples + questions | 0.601 / 0.523 | 0.624 / 0.737 | 0.659 / 0.465 | 0.691 / 0.689 |
| Unseen, 10 examples + questions | 0.613 / 0.647 | 0.586 / 0.784 | 0.675 / 0.590 | 0.663 / 0.751 |

**Gmail cost.** An unsure email costs 20 units for its preview and 60 more for the full text, 80 in all. The
more labels a user tracks, the more often at least one of them is unsure.

| Units per new email | Personal | Enron |
| --- | ---: | ---: |
| Preview only (today) | 20 | 20 |
| Selective, one label | 21.5 to 23.5 | 21.3 to 24.4 |
| Selective, every label (16 personal, 10 per Enron inbox) | 41 to 58 | 32 to 55 |
| Everything in full | 60 | 60 |

Training also needs full text once: 12% to 23% of the personal training email with examples only, and 63% to
72% after questions (Enron: 20% to 40%, and 56% to 72%).

**Settings compared** (tuning splits, familiar senders, 10 examples, scores 0.20 to 0.70 read in full; preview
alone is 0.892 / 0.759).

| Full text used | Today's model, not retrained | Full text for examples only | Full text for all training email |
| --- | --- | --- | --- |
| First 400 characters | 0.905 / 0.737 | 0.906 / 0.771 | 0.911 / 0.762 |
| **First 800 characters** | 0.911 / 0.727 | **0.897 / 0.787** | 0.906 / 0.767 |
| First 1,500 characters | 0.911 / 0.720 | 0.889 / 0.797 | 0.900 / 0.771 |
| Preview + next 400 characters | 0.904 / 0.733 | 0.901 / 0.777 | 0.907 / 0.765 |

- Scoring full text with today's preview-trained model loses recall, so the second model is required.
- Narrowing the range to 0.20-0.55 kept the gain (0.893 / 0.791) and read fewer emails.

**When to revisit:** if missed rejections become a real complaint, as an opt-in for that label only. The app
would then read some email bodies, which the README promises it does not do.

## Tried and Not Used: Ideas That Need No Extra Gmail Reads

Personal inbox, 4 tuning splits, 5 picks of examples. Each cell is recall at today's precision, so a useful
idea has to beat the first row. None does by more than 0.7 points: they label more or fewer emails, which moving the
cutoff already does.

| Idea | Familiar, 5 | Familiar, 10 | Unseen, 5 | Unseen, 10 |
| --- | ---: | ---: | ---: | ---: |
| Today | 0.550 | 0.762 | 0.324 | 0.525 |
| Drop sampled negatives scoring over 0.1 | 0.549 | 0.761 | 0.319 | 0.514 |
| Drop sampled negatives scoring over 0.2 | 0.551 | 0.764 | 0.331 | 0.520 |
| Learn from its own labels over 0.8, up to 10 | 0.483 | 0.734 | 0.316 | 0.465 |
| Learn from its own labels over 0.7, up to 20 | 0.496 | 0.708 | 0.268 | 0.373 |
| Stricter negative filter (0.35) | 0.531 | 0.748 | 0.308 | 0.504 |
| Every unlabeled email as a negative | 0.534 | 0.743 | 0.318 | 0.514 |

What lowering the cutoff itself does (10 examples, precision / recall):

| Cutoff | Personal, familiar | Personal, unseen | Enron, familiar | Enron, unseen |
| ---: | --- | --- | --- | --- |
| **0.45** | 0.888 / 0.737 | 0.875 / 0.472 | 0.852 / 0.360 | 0.810 / 0.148 |
| 0.41 | 0.875 / 0.759 | 0.854 / 0.507 | 0.836 / 0.381 | 0.785 / 0.166 |
| 0.35 | 0.851 / 0.792 | 0.816 / 0.562 | 0.800 / 0.417 | 0.745 / 0.201 |
| 0.30 | 0.827 / 0.822 | 0.781 / 0.609 | 0.762 / 0.452 | 0.694 / 0.237 |

## Tried and Not Used: A Cutoff Per Label

Every label uses the 0.45 cutoff. The idea was to give each label its own, lower where that is safe, so it
finds more. The rule had to work for labels users make themselves, so it could only use what the app knows
about a label: its examples, answers, removals and scores.

**Result: not adopted. Lowering cutoffs from yes/no answers costs precision, and the version that protects
precision changes almost nothing.**

Three rules were frozen before the final test:

- **From answers:** the lowest cutoff where the user's answers between it and 0.45 are at least 70% yes, needing 3
  answers and counting 4 imaginary ones that are half yes. Without answers it stays at 0.45.
- **Only lower:** a logistic regression estimates how likely an email is to belong, from its score and the
  label's number of examples, rejections and answers, share of yes answers, removals, leave-one-out scores and
  number of emails near and above the cutoff. The label's cutoff is where that reaches 70%, between 0.25 and 0.45.
- **Lower and raise:** the same estimate at 60%, between 0.25 and 0.60, so weak labels can become stricter.

The rules were chosen on personal splits 200-203 and three Enron people (beck-s, farmer-d, kaminski-v). The
results are from personal splits 100-109 and 5 splits of the other four Enron people, with 3 random picks of
examples. Because of that, the Enron rows are not comparable with the other Enron tables. Questions follow
the app's rule for 8 rounds, with one wrong label removed per round.

| Personal inbox (P / R) | 0.45 (today) | From answers | Only lower | Lower and raise |
| --- | --- | --- | --- | --- |
| Familiar, 5 examples | 0.929 / 0.550 | same | 0.918 / 0.579 | 0.892 / 0.624 |
| Familiar, 10 examples | 0.882 / 0.762 | same | 0.881 / 0.762 | 0.893 / 0.745 |
| Familiar, 5 examples + 22 questions | 0.898 / 0.881 | 0.845 / 0.891 | 0.898 / 0.882 | 0.934 / 0.852 |
| Familiar, 10 examples + 21 questions | 0.894 / 0.910 | 0.850 / 0.916 | 0.894 / 0.910 | 0.938 / 0.878 |
| Unseen, 5 examples | 0.930 / 0.300 | same | 0.906 / 0.334 | 0.866 / 0.381 |
| Unseen, 10 examples | 0.858 / 0.474 | same | 0.857 / 0.488 | **0.880 / 0.497** |
| Unseen, 5 examples + 19 questions | 0.804 / 0.629 | **0.676** / 0.655 | 0.802 / 0.636 | 0.844 / 0.612 |
| Unseen, 10 examples + 18 questions | 0.820 / 0.700 | **0.706** / 0.733 | 0.821 / 0.704 | 0.879 / 0.657 |

| Enron, four people (P / R) | 0.45 (today) | From answers | Only lower | Lower and raise |
| --- | --- | --- | --- | --- |
| Familiar, 5 examples | 0.929 / 0.246 | same | 0.909 / 0.282 | 0.886 / 0.314 |
| Familiar, 10 examples | 0.872 / 0.371 | same | 0.872 / 0.376 | 0.848 / 0.400 |
| Familiar, 5 examples + 9 questions | 0.901 / 0.461 | 0.868 / 0.513 | 0.899 / 0.474 | 0.906 / 0.455 |
| Familiar, 10 examples + 11 questions | 0.877 / 0.558 | 0.843 / 0.605 | 0.877 / 0.561 | 0.905 / 0.515 |
| Unseen, 5 examples | 0.801 / 0.048 | same | 0.797 / 0.085 | 0.745 / 0.103 |
| Unseen, 10 examples | 0.731 / 0.111 | same | 0.747 / 0.129 | 0.708 / 0.148 |
| Unseen, 5 examples + 8 questions | 0.734 / 0.177 | 0.707 / 0.251 | 0.747 / 0.204 | 0.757 / 0.181 |
| Unseen, 10 examples + 10 questions | 0.711 / 0.267 | 0.651 / 0.324 | 0.721 / 0.284 | 0.755 / 0.226 |

- **From answers** lost precision in every row with questions. On the personal inbox it also found 1 to 6
  points less than a shared cutoff at the same precision.
- **Only lower** is safe from 10 examples (at most 0.1 points of precision lost), but adds 0 to 1.8 points of
  recall. With 5 examples and no questions it costs 0.4 to 2.4 points of precision.
- **Lower and raise** mostly trades recall for precision once there are answers. Its one clear gain on both is
  for unseen senders on the personal inbox, with 10 examples and no questions.

**Why answers do not make lowering safe.** On the personal inbox, questions use up the good near misses. This
is the share of emails scoring 0.35 to 0.45 that really belong. Lowering the cutoff is only free where it is as
high as today's precision, and it never is.

| Emails scoring 0.35 to 0.45 that belong | No questions | After 2 rounds | After 8 rounds |
| --- | ---: | ---: | ---: |
| Personal, familiar, 5 examples | 70% | 44% | 28% |
| Personal, familiar, 10 examples | 51% | 33% | 24% |
| Personal, unseen, 5 examples | 74% | 45% | 35% |
| Personal, unseen, 10 examples | 62% | 46% | 38% |
| Enron, familiar, 5 examples | 79% | 72% | 66% |
| Enron, familiar, 10 examples | 58% | 63% | 60% |
| Enron, unseen, 5 examples | 78% | 72% | 68% |
| Enron, unseen, 10 examples | 58% | 60% | 58% |

**Also tried**

- **Harder conditions** (3 splits, 2 picks): 10% wrong answers, a user tracking one label, near-identical
  examples, and a user who never removes mistakes. "From answers" lost 1.6 to 19.1 points of precision after
  questions in all of them.
- **Letting the new cutoff also decide which questions get asked** (3 splits, 2 picks): the same conclusion.
- **Other ways to set the cutoff, on the tuning splits only:** needing 80% yes answers (rarely changed the
  cutoff, and cost up to 6.3 points of precision for unseen senders when it did), using only the last 10
  answers, the scores of the label's own held-out examples, going just above the highest-scoring non-examples,
  and picking the cutoff by cross-validation. None gave a reliable gain.

The answers are simulated, and Enron with unseen senders is noisy because few emails get labeled.
`measure_cutoffs.py` reproduces everything in this section.

**When to revisit:** only with new information about a label that the scores and answers do not already
contain. A different formula over the same inputs is unlikely to help.

## Tried and Not Used: A Different Language Model

bge-small-en-v1.5 against today's all-MiniLM-L6-v2. The rule was set before scoring: adopt it only if recall
at today's precision rises by at least 3 points on average on the personal inbox and on Enron, and scoring
takes at most 1.5 times as long. One candidate, one configuration, nothing tuned.

**Result: -0.4 points on the personal inbox and +1.3 on Enron. Not adopted.**

"Gain" is in points of recall after moving bge-small's cutoff to today's precision. Same splits, examples and
question rule as the full-text test above (personal: 10 splits, Enron: 5).

| Precision / recall | Personal, today | Personal, bge-small at 0.45 | Gain | Enron, today | Enron, bge-small at 0.45 | Gain |
| --- | --- | --- | ---: | --- | --- | ---: |
| Familiar, 5 examples | 0.930 / 0.544 | 0.916 / 0.570 | -1.3 | 0.896 / 0.223 | 0.896 / 0.211 | -1.2 |
| Familiar, 10 examples | 0.888 / 0.737 | 0.861 / 0.773 | -1.0 | 0.852 / 0.360 | 0.861 / 0.357 | +1.1 |
| Familiar, 5 examples + questions | 0.902 / 0.843 | 0.891 / 0.861 | +1.1 | 0.886 / 0.389 | 0.888 / 0.417 | +3.1 |
| Familiar, 10 examples + questions | 0.895 / 0.891 | 0.879 / 0.904 | +0.4 | 0.861 / 0.478 | 0.861 / 0.496 | +1.8 |
| Unseen, 5 examples | 0.931 / 0.303 | 0.899 / 0.338 | -1.7 | 0.862 / 0.072 | 0.880 / 0.058 | +0.8 |
| Unseen, 10 examples | 0.875 / 0.472 | 0.832 / 0.498 | -5.4 | 0.811 / 0.148 | 0.836 / 0.140 | +1.2 |
| Unseen, 5 examples + questions | 0.818 / 0.594 | 0.832 / 0.611 | +3.1 | 0.817 / 0.164 | 0.813 / 0.184 | +1.5 |
| Unseen, 10 examples + questions | 0.844 / 0.671 | 0.840 / 0.690 | +1.4 | 0.781 / 0.233 | 0.791 / 0.239 | +2.0 |
| **Average gain** (95% range) | | | **-0.4** (-1.8 to +0.7) | | | **+1.3** (-1.8 to +3.6) |

- On the personal inbox bge-small finds more at the 0.45 cutoff, but only by labeling more emails.
- With questions it gains a little in every setup (0.4 to 3.1 points). On Enron it also asks 2 to 3 more per label.
- **The earlier test of bge-small was not fair.** It kept similarity cutoffs chosen for MiniLM. bge-small finds
  almost any two emails similar: 99.9% of pairs pass 0.45, against 7% today, so nearly all sampled negatives
  were dropped. Here the cutoffs were raised to 0.723 and 0.860, which filter the same share of pairs as today.
  This used no labels.
- **Speed** (personal inbox, milliseconds per email, one run each): 24 instead of 19 in a large scan (groups of
  6), and 16 instead of 10 after a pause. Depending on group size it takes 1.2 to 1.9 times as long.
- Only bge-small was tested. The other settings (such as `C` and the field weights) were chosen for MiniLM and
  were not re-tuned, because each extra attempt on the same emails makes a lucky win more likely.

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
# Re-checking labeled emails (needs the private emails and Enron; about 6 minutes, then 2 to 4 for each other line)
.\.venv\Scripts\python.exe benchmark\measure_recheck.py
.\.venv\Scripts\python.exe benchmark\measure_recheck.py --tuning --once
.\.venv\Scripts\python.exe benchmark\measure_recheck.py --once --no-removals
.\.venv\Scripts\python.exe benchmark\measure_recheck.py --once --wrong 0.1
.\.venv\Scripts\python.exe benchmark\measure_recheck.py --careless   # about 7 minutes
# Speed (about 2 minutes, with little else running; add --enron to use the public emails)
.\.venv\Scripts\python.exe benchmark\measure_speed.py

# Enron (the first build downloads 443 MB)
.\.venv\Scripts\python.exe benchmark\build_enron.py
.\.venv\Scripts\python.exe benchmark\measure_enron.py
# Full text near the cutoff (needs private/bodies.jsonl; about 5 minutes each)
.\.venv\Scripts\python.exe benchmark\measure_full_text.py --data personal
.\.venv\Scripts\python.exe benchmark\measure_full_text.py --data enron
# Its settings, wrong answers, and the ideas that need no extra Gmail reads
.\.venv\Scripts\python.exe benchmark\measure_full_text.py --tune
.\.venv\Scripts\python.exe benchmark\measure_full_text.py --data personal --accuracy 0.9
.\.venv\Scripts\python.exe benchmark\measure_full_text.py --ideas
# A cutoff per label (about 4 minutes; needs the private emails and Enron, --help lists the harder conditions)
.\.venv\Scripts\python.exe benchmark\measure_cutoffs.py
# A different language model (about 2 minutes each, personal first; then speed, about 2 minutes)
.\.venv\Scripts\python.exe benchmark\measure_language_model.py --data personal
.\.venv\Scripts\python.exe benchmark\measure_language_model.py --data enron
$env:EMBEDDING_MODEL = "BAAI/bge-small-en-v1.5"; .\.venv\Scripts\python.exe benchmark\measure_speed.py; Remove-Item Env:EMBEDDING_MODEL
# Earlier experiments
.\.venv\Scripts\python.exe benchmark\eval_label_model.py
.\.venv\Scripts\python.exe benchmark\ablation_study.py --stage 1
.\.venv\Scripts\python.exe benchmark\eval_active_learning.py
```
