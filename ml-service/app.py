import time
from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel
from typing import Optional, Dict, Any

from config import COLD_START_THRESHOLD, RETRAIN_STEP
import embedder
import classifier
import dataset
import threading

_RETRAIN_LOCK = threading.Lock()
_ACTIVE_RETRAINING = set()

def _trigger_background_retrain(label_id: str):
    with _RETRAIN_LOCK:
        if label_id in _ACTIVE_RETRAINING:
            return
        _ACTIVE_RETRAINING.add(label_id)

    def _worker():
        try:
            print(f"[OmniLabel] Background retraining started for '{label_id}'...")
            res = classifier.train_model(label_id)
            dataset.invalidate_stats_cache(label_id)
            print(f"[OmniLabel] Background retraining complete for '{label_id}': {res}")
        except Exception as e:
            print(f"[OmniLabel] Background retraining error for '{label_id}': {e}")
        finally:
            with _RETRAIN_LOCK:
                _ACTIVE_RETRAINING.discard(label_id)

    t = threading.Thread(target=_worker, daemon=True)
    t.start()

app = FastAPI(title="OmniLabel ML Service", version="2.0.0")

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

class ClassifyRequest(BaseModel):
    label_id: str
    category_prompt: str
    sender: str = ""
    subject: str = ""
    snippet: str = ""
    force_transformer: bool = True  # Ground Truth: Sentence Transformer evaluated on all dashboard syncs

class ClassifyResponse(BaseModel):
    is_match: bool
    confidence: float
    source: str
    is_trained: bool
    total_samples: int
    positive_samples: int
    negative_samples: int
    model_version: int
    latency_ms: int

class FeedbackRequest(BaseModel):
    label_id: str
    sender: str = ""
    subject: str = ""
    snippet: str = ""
    is_match: bool
    is_user_correction: bool = True

@app.on_event("startup")
def startup_event():
    # Warm up Sentence Transformer on service start
    try:
        print("[OmniLabel] Initializing Sentence Transformer...")
        embedder.get_embedder()
        print("[OmniLabel] ML Service ready.")
    except Exception as e:
        print(f"[OmniLabel] Warning during startup: {e}")

@app.get("/health")
def health():
    return {
        "status": "ok",
        "service": "OmniLabel ML Service",
        "version": "2.0.0"
    }

@app.get("/status/{label_id}")
def get_label_status(label_id: str):
    stats = dataset.get_stats(label_id)
    is_trained = classifier.is_model_trained(label_id)
    return {
        "label_id": label_id,
        "is_trained": is_trained,
        **stats
    }

@app.post("/classify", response_model=ClassifyResponse)
def classify_email(req: ClassifyRequest):
    start_time = time.time()
    text = f"{req.sender} {req.subject} {req.snippet}".strip()
    label_id = req.label_id
    
    # 1. Fast Classifier Inference (reserved for future 4-hr background cron when force_transformer is False)
    if not req.force_transformer and classifier.is_model_trained(label_id):
        pred = classifier.predict(label_id, text)
        if pred is not None:
            is_match, conf, source = pred
            stats = dataset.get_stats(label_id)
            latency_ms = int((time.time() - start_time) * 1000)
            return ClassifyResponse(
                is_match=is_match,
                confidence=conf,
                source=source,
                is_trained=True,
                total_samples=stats["total_samples"],
                positive_samples=stats["positive_samples"],
                negative_samples=stats["negative_samples"],
                model_version=stats["model_version"],
                latency_ms=latency_ms
            )

    # 2. Ground Truth: Fast-Path Zero-shot Dense Embedding via SentenceTransformer (~7-10ms)
    is_match, conf, source = classifier.zero_shot_predict(req.category_prompt, text)

    # Log to training dataset
    dataset.add_sample(label_id, text, is_match, weight=1.0, source=source)
    stats = dataset.get_stats(label_id)

    # 4. Check if we hit the threshold of 25 positive matching emails to train the first model,
    # or if we have accumulated enough new samples (RETRAIN_STEP) to retrain the existing model
    if stats["is_ready_for_training"]:
        if not classifier.is_model_trained(label_id):
            print(f"[OmniLabel] Initial training target reached ({stats['positive_samples']} pos / {stats['negative_samples']} neg). Training initial model for '{label_id}'...")
            train_result = classifier.train_model(label_id)
            print(f"[OmniLabel] Initial training result: {train_result}")
            dataset.invalidate_stats_cache(label_id)
            stats = dataset.get_stats(label_id)
        elif stats["samples_since_last_train"] >= RETRAIN_STEP:
            # Retrain model with new emails in background thread so streaming latency is unaffected
            _trigger_background_retrain(label_id)

    is_now_trained = classifier.is_model_trained(label_id)
    latency_ms = int((time.time() - start_time) * 1000)
    return ClassifyResponse(
        is_match=is_match,
        confidence=conf,
        source=source,
        is_trained=is_now_trained,
        total_samples=stats["total_samples"],
        positive_samples=stats["positive_samples"],
        negative_samples=stats["negative_samples"],
        model_version=stats["model_version"],
        latency_ms=latency_ms
    )

@app.post("/feedback")
def submit_feedback(req: FeedbackRequest):
    text = f"{req.sender} {req.subject} {req.snippet}".strip()
    weight = 3.0 if req.is_user_correction else 1.0
    source = "user_correction" if req.is_user_correction else "user_confirm"

    total = dataset.add_sample(req.label_id, text, req.is_match, weight=weight, source=source)
    stats = dataset.get_stats(req.label_id)

    # Auto-retrain if we have accumulated enough new samples, or immediately if this is a user correction
    retrained = False
    if stats["is_ready_for_training"] and (stats["samples_since_last_train"] >= RETRAIN_STEP or req.is_user_correction):
        print(f"[OmniLabel] Retraining trigger met (+{stats['samples_since_last_train']} samples, user_correction={req.is_user_correction}) for '{req.label_id}'...")
        classifier.train_model(req.label_id)
        dataset.invalidate_stats_cache(req.label_id)
        stats = dataset.get_stats(req.label_id)
        retrained = True

    return {
        "status": "success",
        "label_id": req.label_id,
        "total_samples": stats["total_samples"],
        "retrained": retrained,
        "model_version": stats["model_version"]
    }

@app.post("/train/{label_id}")
def trigger_training(label_id: str):
    dataset.invalidate_stats_cache(label_id)
    result = classifier.train_model(label_id)
    dataset.invalidate_stats_cache(label_id)
    if not result.get("success", False):
        raise HTTPException(status_code=400, detail=result.get("error", "Training failed"))
    return result

@app.post("/clear/{label_id}")
def clear_label_data(label_id: str):
    dataset.clear_dataset(label_id)
    classifier.delete_model(label_id)
    return {"status": "cleared", "label_id": label_id}

@app.post("/clear-all")
def clear_all_data():
    dataset.clear_all()
    classifier.clear_all_models()
    return {"status": "cleared_all"}

