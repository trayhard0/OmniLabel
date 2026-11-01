import json
import time
import pandas as pd
from pathlib import Path
from typing import Dict, Any, Optional
from config import DATA_DIR

def _csv_path(label_id: str) -> Path:
    return DATA_DIR / f"label_{label_id}_samples.csv"

def _meta_path(label_id: str) -> Path:
    return DATA_DIR / f"label_{label_id}_meta.json"

def get_metadata(label_id: str) -> Dict[str, Any]:
    meta_p = _meta_path(label_id)
    if meta_p.exists():
        try:
            with open(meta_p, "r", encoding="utf-8") as f:
                return json.load(f)
        except Exception:
            pass
    return {
        "last_trained_count": 0,
        "model_version": 0,
        "last_trained_at": None,
    }

def save_metadata(label_id: str, meta: Dict[str, Any]):
    with open(_meta_path(label_id), "w", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)

_STATS_CACHE: Dict[str, Dict[str, Any]] = {}

def load_dataset(label_id: str) -> Optional[pd.DataFrame]:
    csv_p = _csv_path(label_id)
    if not csv_p.exists():
        return None
    try:
        df = pd.read_csv(csv_p)
        df = df.dropna(subset=["text", "label"])
        return df
    except Exception:
        return None

def get_stats(label_id: str) -> Dict[str, Any]:
    if label_id in _STATS_CACHE:
        return _STATS_CACHE[label_id]

    df = load_dataset(label_id)
    meta = get_metadata(label_id)
    if df is None or len(df) == 0:
        stats = {
            "total_samples": 0,
            "positive_samples": 0,
            "negative_samples": 0,
            "samples_since_last_train": 0,
            "model_version": meta.get("model_version", 0),
            "is_ready_for_training": False
        }
        _STATS_CACHE[label_id] = stats
        return stats

    total = len(df)
    pos = int((df["label"] == 1).sum())
    neg = int((df["label"] == 0).sum())
    last_trained = meta.get("last_trained_count", 0)

    stats = {
        "total_samples": total,
        "positive_samples": pos,
        "negative_samples": neg,
        "samples_since_last_train": total - last_trained,
        "model_version": meta.get("model_version", 0),
        "is_ready_for_training": pos >= 25 and neg >= 10
    }
    _STATS_CACHE[label_id] = stats
    return stats

def invalidate_stats_cache(label_id: str):
    _STATS_CACHE.pop(label_id, None)

def add_sample(
    label_id: str,
    text: str,
    is_match: bool,
    weight: float = 1.0,
    source: str = "auto"
) -> int:
    """Appends a sample to the training dataset for this label. Returns total sample count."""
    csv_p = _csv_path(label_id)
    clean_text = text.replace("\r", " ").replace("\n", " ").strip()
    escaped_text = clean_text.replace('"', '""')
    
    file_exists = csv_p.exists()
    with open(csv_p, "a", encoding="utf-8") as f:
        if not file_exists:
            f.write("text,label,weight,source,timestamp\n")
        f.write(f'"{escaped_text}",{1 if is_match else 0},{float(weight)},{source},{int(time.time())}\n')

    # Update in-memory stats cache immediately
    stats = get_stats(label_id)
    stats["total_samples"] += 1
    if is_match:
        stats["positive_samples"] += 1
    else:
        stats["negative_samples"] += 1
    stats["samples_since_last_train"] += 1
    stats["is_ready_for_training"] = stats["positive_samples"] >= 25 and stats["negative_samples"] >= 10

    return stats["total_samples"]

def get_sample_count(label_id: str) -> int:
    stats = get_stats(label_id)
    return stats["total_samples"]

def clear_dataset(label_id: str):
    """Clears all training samples and metadata for this label."""
    invalidate_stats_cache(label_id)
    csv_p = _csv_path(label_id)
    if csv_p.exists():
        try:
            csv_p.unlink(missing_ok=True)
        except Exception:
            pass
    meta_p = _meta_path(label_id)
    if meta_p.exists():
        try:
            meta_p.unlink(missing_ok=True)
        except Exception:
            pass

def clear_all():
    """Clears all training samples and metadata for all labels."""
    _STATS_CACHE.clear()
    for f in DATA_DIR.glob("label_*"):
        try:
            f.unlink(missing_ok=True)
        except Exception:
            pass



