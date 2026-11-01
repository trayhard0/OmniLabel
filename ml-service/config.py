import os
from pathlib import Path

# Paths
BASE_DIR = Path(__file__).resolve().parent

# Sentence Transformer Configuration
EMBEDDING_MODEL_NAME = os.getenv("EMBEDDING_MODEL", "all-MiniLM-L6-v2")
SEMANTIC_MATCH_THRESHOLD = float(os.getenv("SEMANTIC_MATCH_THRESHOLD", "0.25"))
