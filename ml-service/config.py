import os
from pathlib import Path

# Paths
BASE_DIR = Path(__file__).resolve().parent

# Saved embeddings live with the app's other private files, outside the repository
VECTOR_STORE_PATH = Path(os.getenv("OMNILABEL_HOME") or Path.home() / ".omnilabel") / "vectors.db"

# Sentence Transformer Configuration
EMBEDDING_MODEL_NAME = os.getenv("EMBEDDING_MODEL", "all-MiniLM-L6-v2")

# Per-label Logistic Regression (selected strictly on familiar splits across
# frozen_emails.json + frozen_emails2.json at k=10 under production-realistic
# sampling; sender-disjoint reported untouched).
# See ml-service/benchmark/ablation_study.py and BENCHMARK_REPORT.md for full results.
LABEL_MODEL_FIELD_WEIGHTS = (0.25, 0.50, 0.25)  # sender, subject, snippet
LABEL_MODEL_C = float(os.getenv("LABEL_MODEL_C", "8.0"))
LABEL_MODEL_THRESHOLD = float(os.getenv("LABEL_MODEL_THRESHOLD", "0.45"))
LABEL_MODEL_CLASS_WEIGHT = os.getenv("LABEL_MODEL_CLASS_WEIGHT", "balanced")
LABEL_MODEL_MAX_ITER = int(os.getenv("LABEL_MODEL_MAX_ITER", "1000"))
LABEL_MODEL_SEED = int(os.getenv("LABEL_MODEL_SEED", "42"))
LABEL_MODEL_DESIGN_K = 10

# Cleaner negative sampling (explicit user rejections are NEVER filtered)
LABEL_MODEL_SAMPLED_NEG_TARGET = int(os.getenv("LABEL_MODEL_SAMPLED_NEG_TARGET", "200"))
LABEL_MODEL_NEG_POS_COSINE_CUTOFF = float(os.getenv("LABEL_MODEL_NEG_POS_COSINE_CUTOFF", "0.45"))
LABEL_MODEL_OTHER_LABEL_COSINE_CUTOFF = float(os.getenv("LABEL_MODEL_OTHER_LABEL_COSINE_CUTOFF", "0.75"))

# Hashed word 1-2gram features appended to weighted dense field embeddings
LABEL_MODEL_WORD_WEIGHT = float(os.getenv("LABEL_MODEL_WORD_WEIGHT", "0.5"))
LABEL_MODEL_WORD_N_FEATURES = int(os.getenv("LABEL_MODEL_WORD_N_FEATURES", str(2**15)))

# Zero-shot fallback (classifier.py) - used only when a label has too few examples to train.
# Raised from 0.22 -> 0.34 from frozen benchmark sweep:
# frozen250 FP 191->52 (P 0.454->0.609), frozen1000 FP 1600->147 (P 0.285->0.690).
SEMANTIC_MATCH_THRESHOLD = float(os.getenv("SEMANTIC_MATCH_THRESHOLD", "0.34"))
SUBJECT_WEIGHT = float(os.getenv("SUBJECT_WEIGHT", "0.60"))
BODY_WEIGHT = float(os.getenv("BODY_WEIGHT", "0.40"))
PROMOTIONAL_AFFINITY_BASELINE = float(os.getenv("PROMO_AFFINITY_BASELINE", "0.35"))
METADATA_PROMO_WEIGHT = float(os.getenv("METADATA_PROMO_WEIGHT", "0.06"))
SOLICITATION_PENALTY_WEIGHT = float(os.getenv("SOLICITATION_PENALTY_WEIGHT", "0.06"))
ANCHOR_MASK_THRESHOLD = float(os.getenv("ANCHOR_MASK_THRESHOLD", "0.45"))
NEGATIVE_NOISE_FLOOR = float(os.getenv("NEGATIVE_NOISE_FLOOR", "0.42"))
NEGATIVE_MARGIN = float(os.getenv("NEGATIVE_MARGIN", "0.08"))
DEFAULT_BATCH_SIZE = int(os.getenv("DEFAULT_BATCH_SIZE", "6"))
