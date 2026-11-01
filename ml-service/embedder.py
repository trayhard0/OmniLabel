import numpy as np
from typing import List, Union
from sentence_transformers import SentenceTransformer
from config import EMBEDDING_MODEL_NAME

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
        return Embedder._model.encode(texts, show_progress_bar=False, normalize_embeddings=True)

def get_embedder() -> Embedder:
    return Embedder.get_instance()

