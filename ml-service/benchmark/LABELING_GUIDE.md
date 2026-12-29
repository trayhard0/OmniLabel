# Labeling guide

How the 1,000-email benchmark is labeled. The emails and their labels are personal and are not in this repo.

An email can have several labels. For each one, a label is **required**, **optional** or absent.
Optional means a reasonable person could go either way, so the model is neither rewarded nor
penalized for it. This matters because the benchmark imitates one user tracking all 16 labels, and
labels overlap: an incomplete application fits "unfinished applications" and "application updates".
Someone tracking only one of them would expect to see it there. Labels are assigned from the sender, subject and snippet, which is the text the model sees.

| Label | Required when the email... | Optional when... |
|---|---|---|
| Application confirmations | says an employer received or is reviewing an application | the outcome is cut off in the snippet |
| Application rejections | says the employer is not moving forward | the outcome is cut off in the snippet |
| Unfinished applications | is about an application started but not submitted | it asks for a further step after applying |
| Application updates | asks for a next step or gives news on an application, and no label above fits (assessments, recruiter requests) | a label above already covers it, or it is a career-site account notice |
| Job alerts | advertises open roles | it is general employer marketing, or LinkedIn's "hired near you" |
| Verification codes | has a code or link that proves identity or an email address | |
| Account security | is about a sign-in, password reset (verification code is then optional), data sharing or fraud | it is a verification code or a new-account notice |
| Social notifications | reports activity or messages on a social platform | it is LinkedIn's "hired near you" |
| Connection requests | is a pending invitation to connect | the invitation was accepted, or it suggests people |
| Promotional emails | sells a product, offer or enrolment | the sale is secondary, or it is employer marketing |
| Newsletters | is periodic editorial content | it is one-off employer marketing |
| Events and webinars | invites the reader to something scheduled | the event is secondary |
| Financial aid | is about aid applications, grants or scholarships | it advertises a scholarship to apply for at another college |
| School | is from the reader's own school, including its financial aid office | it is from another school |
| Banking | is from a bank | |
| Surveys and feedback | asks for feedback | |

## Choosing the labels

A label needs about 15 required emails to be worth scoring. Repeated copies of one email teach and
test very little, so distinct emails matter more than the raw count.

- **Added:** unfinished applications, connection requests, banking, surveys and feedback.
- **Removed:** assessments and interviews (now application updates), LinkedIn messages (one company;
  now social notifications) and work shifts. Each had about 10 emails.
- **Narrowed:** application updates used to be a catch-all. It is now required only when no more
  specific application label fits.
- **Weak:** school, surveys, application updates and financial aid have only 12 or 13 distinct
  emails each, so their individual scores are not reliable.
- **Not covered:** the inbox has almost no appointment or order and shipping emails, so this
  benchmark says nothing about how well the app handles them.

## Checking the labels

Claude labeled every email without seeing the earlier labels or any model prediction, and the
result was hashed before the two sets were compared. `compare_labels.py` reports the agreement.
The inbox owner then settled the 73 disagreements, and each decision was applied to similar emails
too. The four added labels were only spot-checked, because the earlier labels did not include them.
