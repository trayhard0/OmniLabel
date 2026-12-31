"""How long does scoring an email take in the app?

Starts a separate copy of the ML service with an empty store of saved embeddings and times whole
requests to it, the way the backend sends them. Gmail's download time is not included.

"Busy" groups follow each other, as in a large scan. "After a pause" waits 3 seconds before each
group, like a scheduled sync that finds a few new emails.

Run from ml-service/ (about 2 minutes each, one at a time, with little else running):
    python benchmark/measure_speed.py           # personal inbox, needs the private emails
    python benchmark/measure_speed.py --enron   # public emails, run build_enron.py first
"""

import argparse
import json
import os
import random
import socket
import statistics
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
SIZES = [1, 5, 6, 10]
GROUPS = {"busy": 15, "after a pause": 8}
TRAINING = 210  # 10 examples and 200 other emails


def load(enron: bool) -> list:
    path = HERE / ("enron/enron2500.json" if enron else "frozen_emails2.json")
    emails = json.loads(path.read_text(encoding="utf-8"))
    distinct = {tuple(e[k] for k in ("sender", "subject", "snippet")) for e in emails}
    return [{"id": str(i), "sender": a, "subject": b, "snippet": c} for i, (a, b, c) in enumerate(sorted(distinct))]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--enron", action="store_true")
    emails = load(ap.parse_args().enron)
    random.Random(0).shuffle(emails)
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        url = f"http://127.0.0.1:{s.getsockname()[1]}"

    def post(path: str, body: dict) -> float:
        request = urllib.request.Request(url + path, json.dumps(body).encode(), {"Content-Type": "application/json"})
        start = time.perf_counter()
        urllib.request.urlopen(request).read()
        return (time.perf_counter() - start) * 1000

    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as home:
        service = subprocess.Popen(
            [sys.executable, "-m", "uvicorn", "app:app", "--host", "127.0.0.1", "--port", url.rsplit(":", 1)[1]],
            cwd=HERE.parent, env={**os.environ, "OMNILABEL_HOME": home}, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            for _ in range(120):
                try:
                    urllib.request.urlopen(url + "/health").read()
                    break
                except OSError:
                    time.sleep(1)
            # Which emails belong does not affect the time, so the examples are arbitrary
            for label in ("first", "new"):
                post("/train-label", {"label_id": label, "positives": emails[:10], "sampled_negatives": emails[10:TRAINING]})
            unseen = iter(emails[TRAINING:])
            for _ in range(5):
                post("/classify-trained", {"label_id": "first", "emails": [next(unseen)]})

            times, sent = {}, []
            for kind, count in GROUPS.items():
                order = SIZES * count
                random.Random(1).shuffle(order)
                for size in order:
                    group = [next(unseen) for _ in range(size)]
                    if kind != "busy":
                        time.sleep(3)
                    times.setdefault((kind, size), []).append(post("/classify-trained", {"label_id": "first", "emails": group}))
                    if size == 6:
                        sent.append(group)
            saved = [post("/classify-trained", {"label_id": "new", "emails": g}) / 6 for g in sent]
        finally:
            service.terminate()
            service.wait()

    print("New emails, milliseconds (median)")
    for (kind, size), t in sorted(times.items(), key=lambda x: (x[0][0] != "busy", x[0][1])):
        print(f"  {kind:14s} groups of {size:2d}: {statistics.median(t):6.1f} per group, {statistics.median(t) / size:5.1f} per email")
    print(f"Saved emails, new label, groups of 6: {statistics.median(saved):.1f} per email")


if __name__ == "__main__":
    main()
