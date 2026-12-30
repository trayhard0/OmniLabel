"""Remembers the embedding of every text it has seen, so each text goes through the model once.

An embedding depends only on the text and the model, never on a label, so all labels share it and
retraining does not make it stale. Rows are keyed by a hash of the text: the file holds no readable
email text, and a sender who writes often is stored once.
"""

import hashlib
import sqlite3
import threading
from pathlib import Path
from typing import Callable, List

import numpy as np

_BATCH = 500  # SQLite limits how many values one query can hold


class VectorStore:
    def __init__(self, path: Path, model_name: str):
        path.parent.mkdir(parents=True, exist_ok=True)
        self._model = model_name
        self._lock = threading.Lock()
        self._db = sqlite3.connect(path, check_same_thread=False, timeout=5)
        # Each row is about 1.5 KB, so SQLite's default 4 KB pages would be left a quarter empty
        self._db.execute("PRAGMA page_size = 32768")
        with self._db:
            self._db.execute("CREATE TABLE IF NOT EXISTS vectors (key BLOB PRIMARY KEY, vector BLOB NOT NULL)")

    def _key(self, text: str) -> bytes:
        return hashlib.sha256(f"{self._model}\0{text}".encode("utf-8", "surrogatepass")).digest()[:16]

    def encode(self, texts: List[str], compute: Callable[[List[str]], np.ndarray]) -> np.ndarray:
        """Embeddings for texts, in order. Calls compute only for texts not stored yet."""
        keys = [self._key(t) for t in texts]
        wanted = list(dict.fromkeys(keys))
        found = {}
        with self._lock:
            for i in range(0, len(wanted), _BATCH):
                part = wanted[i : i + _BATCH]
                rows = self._db.execute(f"SELECT key, vector FROM vectors WHERE key IN ({','.join('?' * len(part))})", part)
                found.update((k, np.frombuffer(v, dtype=np.float32)) for k, v in rows)
        missing = {k: t for k, t in zip(keys, texts) if k not in found}
        if missing:
            fresh = np.asarray(compute(list(missing.values())), dtype=np.float32)
            found.update(zip(missing, fresh))
            with self._lock, self._db:
                self._db.executemany("INSERT OR REPLACE INTO vectors VALUES (?, ?)", [(k, v.tobytes()) for k, v in zip(missing, fresh)])
        return np.stack([found[k] for k in keys])

    def clear(self) -> None:
        with self._lock:
            with self._db:
                self._db.execute("DELETE FROM vectors")
            self._db.execute("VACUUM")

    def close(self) -> None:
        with self._lock:
            self._db.close()
