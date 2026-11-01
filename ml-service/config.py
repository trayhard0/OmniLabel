import os
from pathlib import Path

# Paths
BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = BASE_DIR / "data"
MODELS_DIR = BASE_DIR / "models"

DATA_DIR.mkdir(parents=True, exist_ok=True)
MODELS_DIR.mkdir(parents=True, exist_ok=True)

# Sentence Transformer Configuration
EMBEDDING_MODEL_NAME = os.getenv("EMBEDDING_MODEL", "all-MiniLM-L6-v2")

# Training & Retraining Thresholds
COLD_START_THRESHOLD = 25    # Minimum labeled samples needed to train first classifier
RETRAIN_STEP = 30            # Retrain model every 30 new samples
DEFAULT_CONFIDENCE_THRESHOLD = 0.50  # Probability threshold to accept a positive match
