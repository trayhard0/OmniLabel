import sqlite3
from typing import List, Optional, Union

import numpy as np
from sentence_transformers import SentenceTransformer
from config import EMBEDDING_MODEL_NAME
from vector_store import VectorStore

_store: Optional[VectorStore] = None


def use_store(store: Optional[VectorStore]) -> None:
    """The app saves embeddings between runs. Benchmarks do not, so they always measure the model itself."""
    global _store
    _store = store


class Embedder:
    """Singleton wrapper for the SentenceTransformer embedding model."""
    _instance = None
    _model = None

    @classmethod
    def get_instance(cls) -> "Embedder":
        if cls._instance is None:
            cls._instance = cls()
        return cls._instance

    def __init__(self):
        if Embedder._model is None:
            print(f"[Embedder] Loading SentenceTransformer: {EMBEDDING_MODEL_NAME}...")
            Embedder._model = SentenceTransformer(EMBEDDING_MODEL_NAME)
            print("[Embedder] Model loaded successfully.")

    def encode(self, texts: Union[str, List[str]]) -> np.ndarray:
        if isinstance(texts, str):
            texts = [texts]
        if _store is not None and texts:
            try:
                return _store.encode(texts, self._compute)
            except sqlite3.Error as e:
                print(f"[Embedder] Saved embeddings are unavailable, computing instead: {e}")
        return self._compute(texts)

    @staticmethod
    def _compute(texts: List[str]) -> np.ndarray:
        return Embedder._model.encode(texts, show_progress_bar=False, normalize_embeddings=True)

def get_embedder() -> Embedder:
    return Embedder.get_instance()


def clear_store() -> None:
    if _store is not None:
        _store.clear()
