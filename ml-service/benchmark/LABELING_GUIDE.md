# Labeling guide

How the 1,000-email benchmark is labeled. The emails and their labels are personal and are not in this repo.

An email can have several labels. For each one, a label is **required**, **optional** or absent.
Optional means a reasonable person could go either way, so the model is neither rewarded nor
penalized for it. Labels are assigned from the sender, subject and snippet, which is the text the model sees.

| Label | Required when the email... | Optional when... |
|---|---|---|
| Application confirmations | says an employer received or is reviewing an application | the outcome is cut off in the snippet |
| Application rejections | says the employer is not moving forward | the outcome is cut off in the snippet |
| Unfinished applications | is about an application started but not submitted | it asks for a further step after applying |
| Job alerts | advertises open roles | it is general employer marketing |
| Verification codes | has a code or link that proves identity or an email address | |
| Account security | is about a sign-in, password reset, data sharing or fraud | it is a verification code or a new-account notice |
| Social notifications | reports activity or messages on a social platform | |
| Connection requests | is a pending invitation to connect | the invitation was accepted, or it suggests people |
| Promotional emails | sells a product, offer or enrolment | the sale is secondary |
| Newsletters | is periodic editorial content | |
| Events and webinars | invites the reader to something scheduled | the event is secondary |
| Financial aid | is about aid applications, grants or scholarships | aid is mentioned in passing |
| School | is from the reader's own school | it is from another school |
| Banking | is from a bank | |
| Surveys and feedback | asks for feedback | |

## Choosing the labels

A label needs about 15 required emails to be worth scoring. Repeated copies of one email teach and
test very little, so distinct emails matter more than the raw count.

- **Added:** unfinished applications, connection requests, banking, surveys and feedback.
- **Removed:** application updates (a catch-all that overlapped other labels), assessments and
  interviews, LinkedIn messages (one company; now social notifications) and work shifts. The last
  three had about 10 emails each.
- **Weak:** school and surveys have only 12 distinct emails each, so their scores are not reliable.
- **Not covered:** the inbox has almost no appointment or order and shipping emails, so this
  benchmark says nothing about how well the app handles them.

## Checking the labels

Claude labeled every email without seeing the earlier labels or any model prediction, and the
result was hashed before the two sets were compared. `compare_labels.py` reports the agreement.
Disagreements are settled by the inbox owner. The four added labels have no second labeler.
