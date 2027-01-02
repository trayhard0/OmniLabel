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
emails takes about 3 seconds on my computer, not counting the time to download them from Gmail.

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

When it starts, and then once a day, OmniLabel asks GitHub for the number of the latest version, so it can
tell you about updates. The request includes nothing from your email or your labels.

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

OmniLabel runs on Windows 10 and 11. You don't need to use the terminal.

1. Download [OmniLabel.zip](https://github.com/trayhard0/OmniLabel/releases/latest/download/OmniLabel.zip).
2. Right-click the downloaded file and choose **Properties**. Tick **Unblock** at the bottom and click
   **OK**. Windows marks files from the internet, and it can refuse to run them without this step.
3. Right-click the file again, choose **Extract All**, and pick a place where the folder can stay.
4. Open the folder and double-click **OmniLabel** (`OmniLabel.cmd`).

The first time, a window opens and walks you through the rest:

- **Programs.** If Java or Python is missing, it asks before installing them.
- **Packages.** It downloads the packages and the language model. This can take several minutes.
- **Your Gmail.** Google only lets a program read your mail if it is registered with them, so you make
  your own private registration. It's free. The window opens the two Google pages, tells you what to
  click, and picks up the file Google gives you. Use the Gmail account you want to organize, because
  the registration only works for the account that made it.

Then OmniLabel opens in your browser. The first time it needs your mail, Google asks you to sign in and
allow access to Gmail.

After that, double-clicking **OmniLabel** just opens it. You can also bookmark http://127.0.0.1:8765,
which works whenever OmniLabel is running. If setup gets interrupted, double-click it again and it
continues where it stopped.

To stop OmniLabel, right-click `scripts\stop.ps1` and choose **Run with PowerShell**.

### Ports

OmniLabel only accepts connections from your own computer. It uses these ports:

| Port | Used for |
| --- | --- |
| 8765 | The page and the backend |
| 8766 | The Python service that classifies emails |
| Any free port | The database, and Google's sign-in while you are signing in |

If another program already has 8765 or 8766, OmniLabel moves to the next free port and keeps using it.
Double-clicking **OmniLabel** always opens the right address. The ports it is using now are in
`.omnilabel\ports.json` in your user folder.

### Updating

When there is a new version, an "Update available" button appears at the top of the page. Click it, then
**Update now**. OmniLabel downloads the new version, installs it and restarts, which takes a few minutes. Your
labels, training and Google sign-in are kept, because they are stored in a folder called `.omnilabel` in your
user folder.

The new version is installed next to the old one, and the old one is only deleted once the new one is
running. If something goes wrong, the old version is put back along with a copy of your data from just before
the update.

Versions before 1.1.0 cannot do this. Download the new version and open it the same way as the first time. It
takes over from the old one, and you can delete the old folder afterwards.

### Running it from the source code

Clone the repository and double-click `OmniLabel.cmd` in it. It also needs Node.js and a Java compiler,
because it builds the app first, and it asks before installing those too. This way, labels are stored in
`backend\data` inside the project.

If you work on the page with `npm run dev`, Vite serves it on port 5173 and expects the backend on 8765.

## Using it

1. Pick one of the starter labels and add examples, or click **New label** to track something of your
   own. Tick 5 to 10 emails that belong in it. Varied examples work better than five copies of the
   same newsletter.
2. Click **Add emails** to scan 100 recent emails, or use the arrow next to it to scan 500.
3. Go through the results. Click **Correct** or **Remove**, and answer the questions if there are any. Two
   bars show how far along a label is. Aim for 10 examples and 20 yes or no answers.
4. After correcting a label, click **Re-check emails**. It scores your saved emails again with what the
   label has learned and lists the changes it suggests. Nothing changes until you choose, and you can undo it.
5. Turn on **Auto-sync** and choose when it checks for new mail: every so often, from 10 minutes to
   12 hours, or once a day at a time you pick. If you read your email at 9:00, set it to 8:50 and your
   labels will be ready. It starts when you log in to Windows and catches up on anything it missed while
   the computer was off.

That's the setup done. From here you can stay in Gmail. If OmniLabel gets one wrong, fix the label
there, and it will learn from the change.

![Picking example emails for a label](docs/pick-examples.png)

Deleting a label in OmniLabel also deletes it from Gmail. The emails themselves are not deleted.

## Something I tried and dropped

I wanted OmniLabel to be a proper `OmniLabel.exe`, partly because its startup entry in Task Manager just
said "powershell". I built a small launcher and it worked, but it wasn't signed. Smart App Control, a
protection in Windows 11, judges every unsigned program separately. It blocked 1 of the 9 copies I
built from the same code. For some people, OmniLabel would have silently never started. Signing it costs
money every year, so I went with a plain script that anyone can open and read.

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
