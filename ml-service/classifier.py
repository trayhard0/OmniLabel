from typing import Tuple, Dict, Any
from embedder import get_embedder
from config import SEMANTIC_MATCH_THRESHOLD

_PROMPT_EMBEDDINGS: Dict[str, Any] = {}

def zero_shot_predict(category_prompt: str, text: str) -> Tuple[bool, float, str]:
    """
    Pure, generalized zero-shot semantic matching via SentenceTransformer embeddings.
    Directly evaluates semantic alignment between the candidate email and the category definition.
    Runs in ~5-10ms with 100% deterministic local inference.
    """
    embedder = get_embedder()
    if category_prompt not in _PROMPT_EMBEDDINGS:
        _PROMPT_EMBEDDINGS[category_prompt] = embedder.encode(category_prompt)

    cat_vec = _PROMPT_EMBEDDINGS[category_prompt]
    text_vec = embedder.encode(text)

    # Cosine similarity directly between email and category definition
    sim = float((text_vec * cat_vec).sum())

    is_match = sim >= SEMANTIC_MATCH_THRESHOLD

    # Calculate true confidence score (0.05 - 0.99):
    # - At threshold, confidence is ~50%
    # - Matches (sim >= threshold) scale from 50% to 99%
    # - Non-matches (sim < threshold) scale smoothly from ~49% down to 5% based on semantic distance
    if sim >= SEMANTIC_MATCH_THRESHOLD:
        conf = round(min(0.99, 0.50 + ((sim - SEMANTIC_MATCH_THRESHOLD) / 0.45) * 0.49), 2)
    else:
        norm_sim = max(0.0, sim)
        conf = round(max(0.05, (norm_sim / SEMANTIC_MATCH_THRESHOLD) * 0.49), 2)

    return is_match, conf, "sentence-transformer"
