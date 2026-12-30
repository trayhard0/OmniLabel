# OmniLabel

OmniLabel keeps track of whatever matters to you, using Gmail's own labels. You show it a few emails
that belong together and it looks for others like them. Once it's set up, you can close the page and
keep using Gmail as you always have. New mail gets labeled in the background while your computer is on.

![A label in OmniLabel, with two emails it is unsure about and the emails it has labeled](docs/label-page.png)

*All emails in these screenshots are made up.*

## Why I made this

This began as a hackathon project for tracking job applications. Most job trackers live on their own
website, which means one more account and one more place to check. Our idea was to skip that and use
Gmail's labels to show where each application stood: submitted, assessment, interview or offer.

That is as far as we got. The main problems were speed and accuracy. We were running a small LLM
(Qwen 2.5 3B) on our own machine. It took around 3 seconds per email, and it wasn't good at telling a
rejection from a confirmation that you had applied.

After the hackathon I thought it over and changed the idea. Everyone wants to keep tabs on something
different, so why only job applications? I rebuilt it as a general tool that learns any label from your
own examples. I also replaced the LLM with sentence transformers, which are much faster: scoring 225
emails takes under 2 seconds on my computer, not counting the time to download them from Gmail.

The goal is for the website to drop out of the picture. You visit it to set up your labels and answer a
few questions, and after that everything happens in Gmail.

## How it works

1. **You pick examples.** Five to ten emails are enough to start a label.
2. **It learns the label.** A small language model turns each email's sender, subject and preview into
   numbers that capture its meaning. OmniLabel combines those with the words themselves and trains a
   separate classifier for each label, using your examples and emails that don't look like them.
3. **It labels your mail.** Every email it scans gets a score, and the ones above the cutoff get the
   label in Gmail.
4. **You correct it.** Removing a wrong email teaches it what doesn't belong. It also asks about emails
   that just missed the cutoff, since you would never notice those yourself.

You don't have to come back to the website to correct it. Add or remove a label in Gmail and OmniLabel
learns from that too, the next time it syncs.

There are three parts: a React page, a Spring Boot backend that talks to Gmail and stores the results,
and a FastAPI service in Python that does the learning.

### Privacy

Your emails are not sent to any outside AI service. The language model (all-MiniLM-L6-v2) is
downloaded once and runs on your computer. Senders, subjects and previews are stored in a local
database, and full email bodies are never read.

## How well it works

I tested it on 1,000 emails from my own inbox, using 16 labels and 10 examples per label. An AI model
assigned the correct answers without seeing OmniLabel's predictions, and I settled the cases where they
disagreed with an earlier set. Precision is how many of the emails it labeled were right. Recall is how
many of the right emails it found.

| Test | Precision | Recall |
| --- | ---: | ---: |
| Senders it has seen before | 89% | 74% |
| Senders it has never seen | 88% | 48% |

It is usually right when it labels something, but it misses a lot from new senders until you correct
it a few times. Telling job rejections from confirmations, the problem from the hackathon, is still the
hardest part. The two read almost the same, and it finds only about half of the rejections.

I also ran it on 2,500 public Enron emails, where it did noticeably worse. Those numbers, and the ideas
that didn't work out, are in the [benchmark report](ml-service/benchmark/BENCHMARK_REPORT.md).

## Setup

The start scripts are for Windows. Install these first:

- [Git](https://git-scm.com/downloads)
- [Java](https://adoptium.net/) 17 or newer
- [Python](https://www.python.org/downloads/) 3.14
- [Node.js](https://nodejs.org/) and [pnpm](https://pnpm.io/installation)

### 1. Let OmniLabel use your Gmail

Google only lets a program read your mail if it is registered with them. You register your own private
copy, so your mail stays between you and Google. It's free, and you don't need to have used Google
Cloud before.

**Create the registration**

1. Open Google's [personal app setup page](https://console.cloud.google.com/auth/overview/personal) and
   sign in with the Gmail account you want to organize. It has to be the same account, because a
   personal app only works for the person who made it.
2. If Google asks you to accept its terms, accept them. You can ignore any offer of a free trial or
   billing account.
3. Let it create a new project. If it asks for an app name, enter `OmniLabel`, and choose your own
   address as the support email.
4. For the application type, choose **Desktop app**. Leave the AI-powered agent box unticked.
5. Accept the terms and click **Continue**.
6. A window shows your client ID and client secret. Click **Download JSON** before you close it, because
   Google only shows the full secret once. This file identifies your copy of OmniLabel, so don't share it.

**Turn on Gmail for it**

7. Open the [Gmail API page](https://console.cloud.google.com/apis/library/gmail.googleapis.com). Check
   that the project name at the top is the one you just made, then click **Enable**.

**Put the file where OmniLabel looks for it**

8. Open PowerShell from the Start menu and paste these two lines. They create a folder called
   `.omnilabel` in your user folder, then move the file there and rename it to `client_secret.json`.

   ```powershell
   New-Item -ItemType Directory -Force "$HOME\.omnilabel"
   Move-Item "$HOME\Downloads\client_secret*.json" "$HOME\.omnilabel\client_secret.json"
   ```

   If the second line fails, your browser saved the file somewhere else, or there is more than one file
   with that name in Downloads. Move the right one yourself and give it that exact name.

### 2. Install

```powershell
git clone https://github.com/trayhard0/OmniLabel.git
cd OmniLabel

cd ml-service
python -m venv .venv
.\.venv\Scripts\pip install -r requirements.txt

cd ..\frontend
pnpm install
cd ..
```

### 3. Start it

```powershell
powershell -ExecutionPolicy Bypass -File scripts\start.ps1 -Open
```

The first start takes longer because it builds the backend and downloads the language model. The page
opens at http://127.0.0.1:5173.

The first time OmniLabel needs your mail, a Google sign-in page opens in your browser. Choose the same
account as before and allow access to Gmail. OmniLabel needs that access to read your emails and add or
remove labels.

To stop it:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\stop.ps1
```

## Using it

1. Pick one of the starter labels and add examples, or click **New label** to track something of your
   own. Tick 5 to 10 emails that belong in it. Varied examples work better than five copies of the
   same newsletter.
2. Click **Add emails** to scan 100 recent emails, or use the arrow next to it to scan 500.
3. Go through the results. Click **Correct** or **Remove**, and answer the questions if there are any.
4. Turn on **Auto-sync** and choose when it checks for new mail: every so often, from 10 minutes to
   12 hours, or once a day at a time you pick. If you read your email at 9:00, set it to 8:50 and your
   labels will be ready. It starts when you log in to Windows and catches up on anything it missed while
   the computer was off.

That's the setup done. From here you can stay in Gmail. If OmniLabel gets one wrong, fix the label
there, and it will learn from the change.

![Picking example emails for a label](docs/pick-examples.png)

Deleting a label in OmniLabel also deletes it from Gmail. The emails themselves are not deleted.

## Running the tests

```powershell
cd backend
.\mvnw.cmd test

cd ..\ml-service
.\.venv\Scripts\python -m unittest
```

The backend tests use a fake Gmail, so they never touch your account.

## License

[MIT](LICENSE)
