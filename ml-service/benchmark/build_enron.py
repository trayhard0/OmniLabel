"""Build a 2,500-email Enron benchmark from folders people made themselves.

Seven Enron employees each sorted mail into their own folders, which is what an OmniLabel user
does with labels. The folder is the label, so no AI or outside labeler is involved. Each person
is a separate inbox with their own labels.

Rules, fixed before any scoring:
- system folders (inbox, sent, deleted...) are ignored, because nobody chose them as a topic
- each person's 10 largest folders with at least 15 distinct emails are used
- every folder keeps 15 emails, and the rest of the sample is random, so big folders stay big
- the model gets the sender, subject and first 200 characters, about what Gmail's snippet gives

The first run streams the 443 MB archive and keeps only these people's folders.

    python benchmark/build_enron.py
"""

import email
import email.policy
import hashlib
import json
import random
import re
import tarfile
import urllib.request
from collections import Counter, defaultdict
from pathlib import Path

URL = "https://www.cs.cmu.edu/~enron/enron_mail_20150507.tar.gz"
OUT = Path(__file__).resolve().parent / "enron"
PEOPLE = ["beck-s", "farmer-d", "kaminski-v", "kitchen-l", "lokay-m", "sanders-r", "williams-w3"]
SYSTEM = {
    "all_documents", "calendar", "contacts", "deleted_items", "discussion_threads", "drafts", "inbox",
    "journal", "notes_inbox", "outbox", "sent", "sent_items", "_sent", "_sent_mail", "tasks",
}
TOTAL, MAX_FOLDERS, MIN_EMAILS, SNIPPET, SEED = 2500, 10, 15, 200, 42


class HashingReader:
    def __init__(self, stream):
        self.stream, self.sha, self.size = stream, hashlib.sha256(), 0

    def read(self, n=-1):
        data = self.stream.read(n)
        self.sha.update(data)
        self.size += len(data)
        return data


def parse(raw: bytes) -> dict:
    msg = email.message_from_bytes(raw, policy=email.policy.compat32)
    clean = lambda s: re.sub(r"\s+", " ", str(s or "")).strip()
    name = re.sub(r"<.*?>|@\S+", "", clean(msg["X-From"])).strip(' "')
    body = msg.get_payload(decode=True) or b""
    return {"sender": f"{name} <{clean(msg['From'])}>", "subject": clean(msg["Subject"]),
            "body": clean(body.decode("latin-1"))[:2000]}


def download() -> dict:
    pool = defaultdict(list)
    with urllib.request.urlopen(URL, timeout=120) as resp:
        reader = HashingReader(resp)
        with tarfile.open(fileobj=reader, mode="r|gz") as tar:
            for member in tar:
                parts = member.name.split("/")
                if len(parts) < 4 or not member.isfile() or parts[1] not in PEOPLE or parts[2].lower() in SYSTEM:
                    continue
                pool[parts[1]].append({**parse(tar.extractfile(member).read()), "folder": "/".join(parts[2:-1])})
        while reader.read(1 << 20):
            pass
    print("downloaded", reader.size, "bytes, sha256", reader.sha.hexdigest())
    return pool


def main() -> None:
    OUT.mkdir(exist_ok=True)
    cache = OUT / "pool.json"
    if not cache.exists():
        cache.write_text(json.dumps(download()), encoding="utf-8")
    pool = json.loads(cache.read_text(encoding="utf-8"))

    rng, sample = random.Random(SEED), []
    for i, person in enumerate(PEOPLE):
        distinct = {}
        for m in pool[person]:
            key = (m["sender"], m["subject"], m["body"][:SNIPPET])
            distinct.setdefault(key, {**m, "labels": set()})["labels"].add(m["folder"])
        sizes = Counter(f for m in distinct.values() for f in m["labels"])
        folders = [f for f, n in sorted(sizes.items(), key=lambda x: (-x[1], x[0])) if n >= MIN_EMAILS][:MAX_FOLDERS]
        emails = [m for m in distinct.values() if m["labels"] & set(folders)]
        rng.shuffle(emails)

        target = TOTAL * (i + 1) // len(PEOPLE) - TOTAL * i // len(PEOPLE)
        have, first, rest = Counter(), [], []
        for m in emails:
            needed = any(have[f] < MIN_EMAILS for f in m["labels"] if f in folders)
            (first if needed else rest).append(m)
            if needed:
                have.update(m["labels"])
        chosen = (first + rest)[:target]
        for n, m in enumerate(chosen):
            sample.append({"id": f"{person}-{n}", "person": person, "sender": m["sender"], "subject": m["subject"],
                           "snippet": m["body"][:SNIPPET], "labels": sorted(m["labels"] & set(folders)), "optional_labels": []})
        used = Counter(f for m in chosen for f in m["labels"] if f in folders)
        print(f"{person:12s} {len(pool[person]):6d} filed, {len(distinct):6d} distinct, {len(sizes):3d} folders -> {len(chosen)} emails: {dict(used.most_common())}")
    (OUT / "enron2500.json").write_text(json.dumps(sample), encoding="utf-8")
    print(len(sample), "emails written")


if __name__ == "__main__":
    main()
