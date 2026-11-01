import os
from pathlib import Path

# Paths
BASE_DIR = Path(__file__).resolve().parent

# Sentence Transformer Configuration
EMBEDDING_MODEL_NAME = os.getenv("EMBEDDING_MODEL", "all-MiniLM-L6-v2")
SEMANTIC_MATCH_THRESHOLD = float(os.getenv("SEMANTIC_MATCH_THRESHOLD", "0.22"))

# Multi-Anchor Field Weighting (60% Subject / 40% Body)
SUBJECT_WEIGHT = float(os.getenv("SUBJECT_WEIGHT", "0.60"))
BODY_WEIGHT = float(os.getenv("BODY_WEIGHT", "0.40"))

# Dynamic Metadata & Pragmatic State Projection
PROMOTIONAL_AFFINITY_BASELINE = float(os.getenv("PROMO_AFFINITY_BASELINE", "0.35"))
METADATA_PROMO_WEIGHT = float(os.getenv("METADATA_PROMO_WEIGHT", "0.06"))
SOLICITATION_PENALTY_WEIGHT = float(os.getenv("SOLICITATION_PENALTY_WEIGHT", "0.06"))
ANCHOR_MASK_THRESHOLD = float(os.getenv("ANCHOR_MASK_THRESHOLD", "0.45"))

# Universal Negative Semantic Anchors
NEGATIVE_NOISE_FLOOR = float(os.getenv("NEGATIVE_NOISE_FLOOR", "0.42"))
NEGATIVE_MARGIN = float(os.getenv("NEGATIVE_MARGIN", "0.08"))
DEFAULT_BATCH_SIZE = int(os.getenv("DEFAULT_BATCH_SIZE", "6"))
