from contextlib import asynccontextmanager
import sqlite3
import threading
import time
from typing import Dict, List, Optional

from fastapi import FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field

import classifier
import config
import embedder
import label_model
from vector_store import VectorStore


@asynccontextmanager
async def lifespan(app: FastAPI):
    store = None
    try:
        print("[OmniLabel] Loading local SentenceTransformer...")
        embedder.get_embedder()
        try:
            store = VectorStore(config.VECTOR_STORE_PATH, config.EMBEDDING_MODEL_NAME)
            embedder.use_store(store)
        except (sqlite3.Error, OSError) as e:
            print(f"[OmniLabel] Embeddings will not be saved: {e}")
        classifier.get_negative_vectors()
        classifier.get_state_vectors()
        print("[OmniLabel] ML Service ready.")
    except Exception as e:
        print(f"[OmniLabel] Warning during startup: {e}")
    yield
    if store is not None:
        embedder.use_store(None)
        store.close()


app = FastAPI(title="OmniLabel ML Service", version="4.0.0", lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# Thread-safe in-memory store for trained per-label models.
# Backend owns the source-of-truth training sets and retrains on startup or 404.
_store_lock = threading.Lock()
_trained: Dict[str, label_model.LabelModel] = {}


class EmailItem(BaseModel):
    id: str = ""
    sender: str = ""
    subject: str = ""
    snippet: str = ""
    is_promotional: bool = False


class HealthResponse(BaseModel):
    status: str
    service: str
    model: str
    version: str
    trained_labels: int
    global_threshold: float


# ---- Zero-shot fallback schemas ----

class ClassifyRequest(BaseModel):
    category_prompt: str
    sender: str = ""
    subject: str = ""
    snippet: str = ""
    label_id: str = ""
    is_promotional: bool = False


class ClassifyResponse(BaseModel):
    is_match: bool


class BatchClassifyRequest(BaseModel):
    label_id: str = ""
    category_prompt: str
    emails: List[EmailItem]


class BatchItemResult(BaseModel):
    id: str
    is_match: bool
    effective_score: float = 0.0
    raw_similarity: float = 0.0
    negative_similarity: float = 0.0
    is_noise: bool = False


class BatchClassifyResponse(BaseModel):
    results: List[BatchItemResult]
    batch_size: int
    embed_and_score_ms: float


# ---- Trained per-label model schemas ----

class TrainLabelRequest(BaseModel):
    label_id: str
    positives: List[EmailItem]
    negatives: List[EmailItem] = Field(default_factory=list)
    explicit_negatives: List[EmailItem] = Field(default_factory=list)
    sampled_negatives: List[EmailItem] = Field(default_factory=list)
    other_label_examples: List[EmailItem] = Field(default_factory=list)
    version: int = 1


class TrainLabelResponse(BaseModel):
    label_id: str
    version: int
    applied: bool
    positives: int
    negatives: int
    train_ms: float
    explicit_negatives_kept: int = 0
    sampled_negatives_kept: int = 0
    sampled_negatives_dropped: int = 0
    other_label_negatives_added: int = 0
    other_label_negatives_dropped: int = 0


class TrainedItemResult(BaseModel):
    id: str
    is_match: bool
    score: float


class TrainedClassifyRequest(BaseModel):
    label_id: str
    emails: List[EmailItem]
    threshold: Optional[float] = Field(default=None, ge=0.01, le=0.99)


class TrainedClassifyResponse(BaseModel):
    label_id: str
    version: int
    results: List[TrainedItemResult]
    batch_size: int
    threshold_used: float
    embed_and_score_ms: float


class MultiLabelClassifyRequest(BaseModel):
    label_ids: List[str]
    emails: List[EmailItem]
    threshold: Optional[float] = Field(default=None, ge=0.01, le=0.99)


class MultiLabelClassifyResponse(BaseModel):
    results_by_label: Dict[str, List[TrainedItemResult]]
    missing_label_ids: List[str]
    batch_size: int
    threshold_used: float
    embed_and_score_ms: float


@app.get("/health", response_model=HealthResponse)
def health():
    with _store_lock:
        count = len(_trained)
    return HealthResponse(
        status="ok",
        service="OmniLabel ML Service",
        model=config.EMBEDDING_MODEL_NAME,
        version="4.0.0",
        trained_labels=count,
        global_threshold=config.LABEL_MODEL_THRESHOLD,
    )


@app.delete("/saved-embeddings")
def clear_saved_embeddings():
    """Part of a full reset: forget everything derived from the user's emails."""
    embedder.clear_store()
    return {"cleared": True}


@app.post("/classify", response_model=ClassifyResponse)
def classify_email(req: ClassifyRequest):
    is_match = classifier.zero_shot_predict(
        req.category_prompt,
        req.sender,
        req.subject,
        req.snippet,
        req.is_promotional,
    )
    return ClassifyResponse(is_match=is_match)


@app.post("/classify-batch", response_model=BatchClassifyResponse)
def classify_batch_endpoint(req: BatchClassifyRequest):
    t0 = time.perf_counter()
    emails_payload = [e.model_dump() for e in req.emails]
    results = classifier.classify_batch(req.category_prompt, emails_payload)
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    return BatchClassifyResponse(
        results=[
            BatchItemResult(
                id=r["id"],
                is_match=r["is_match"],
                effective_score=r["effective_score"],
                raw_similarity=r["raw_similarity"],
                negative_similarity=r["negative_similarity"],
                is_noise=r["is_noise"],
            )
            for r in results
        ],
        batch_size=len(results),
        embed_and_score_ms=elapsed_ms,
    )


@app.post("/train-label", response_model=TrainLabelResponse)
def train_label(req: TrainLabelRequest):
    label_id = req.label_id.strip()
    if not label_id:
        raise HTTPException(status_code=400, detail="label_id must not be blank")
    if not req.positives or not (
        req.negatives or req.explicit_negatives or req.sampled_negatives or req.other_label_examples
    ):
        raise HTTPException(
            status_code=400,
            detail="at least one positive and one negative example are required",
        )

    # Check version before doing embedding work
    with _store_lock:
        existing = _trained.get(label_id)
        if existing is not None and req.version < existing.version:
            st = existing.negative_stats
            return TrainLabelResponse(
                label_id=label_id,
                version=existing.version,
                applied=False,
                positives=existing.positive_count,
                negatives=existing.negative_count,
                train_ms=0.0,
                explicit_negatives_kept=st.get("explicit_negatives_kept", 0),
                sampled_negatives_kept=st.get("sampled_negatives_kept", 0),
                sampled_negatives_dropped=st.get("sampled_negatives_dropped", 0),
                other_label_negatives_added=st.get("other_label_negatives_added", 0),
                other_label_negatives_dropped=st.get("other_label_negatives_dropped", 0),
            )

    t0 = time.perf_counter()
    try:
        model = label_model.LabelModel(version=req.version).train(
            [e.model_dump() for e in req.positives],
            negatives=[e.model_dump() for e in req.negatives],
            version=req.version,
            explicit_negatives=[e.model_dump() for e in req.explicit_negatives],
            sampled_negatives=[e.model_dump() for e in req.sampled_negatives],
            other_label_examples=[e.model_dump() for e in req.other_label_examples],
        )
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)

    with _store_lock:
        current = _trained.get(label_id)
        if current is not None and req.version < current.version:
            st = current.negative_stats
            return TrainLabelResponse(
                label_id=label_id,
                version=current.version,
                applied=False,
                positives=current.positive_count,
                negatives=current.negative_count,
                train_ms=elapsed_ms,
                explicit_negatives_kept=st.get("explicit_negatives_kept", 0),
                sampled_negatives_kept=st.get("sampled_negatives_kept", 0),
                sampled_negatives_dropped=st.get("sampled_negatives_dropped", 0),
                other_label_negatives_added=st.get("other_label_negatives_added", 0),
                other_label_negatives_dropped=st.get("other_label_negatives_dropped", 0),
            )
        _trained[label_id] = model

    st = model.negative_stats
    return TrainLabelResponse(
        label_id=label_id,
        version=model.version,
        applied=True,
        positives=model.positive_count,
        negatives=model.negative_count,
        train_ms=elapsed_ms,
        explicit_negatives_kept=st.get("explicit_negatives_kept", 0),
        sampled_negatives_kept=st.get("sampled_negatives_kept", 0),
        sampled_negatives_dropped=st.get("sampled_negatives_dropped", 0),
        other_label_negatives_added=st.get("other_label_negatives_added", 0),
        other_label_negatives_dropped=st.get("other_label_negatives_dropped", 0),
    )


@app.post("/classify-trained", response_model=TrainedClassifyResponse)
def classify_trained(req: TrainedClassifyRequest):
    label_id = req.label_id.strip()
    if not label_id:
        raise HTTPException(status_code=400, detail="label_id must not be blank")

    with _store_lock:
        model = _trained.get(label_id)
    if model is None:
        raise HTTPException(status_code=404, detail=f"label '{label_id}' is not trained")

    threshold = req.threshold if req.threshold is not None else config.LABEL_MODEL_THRESHOLD
    t0 = time.perf_counter()
    payload = [e.model_dump() for e in req.emails]
    results = model.predict(payload, threshold=threshold)
    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)

    return TrainedClassifyResponse(
        label_id=label_id,
        version=model.version,
        results=[TrainedItemResult(**r) for r in results],
        batch_size=len(results),
        threshold_used=threshold,
        embed_and_score_ms=elapsed_ms,
    )


@app.post("/classify-trained-batch", response_model=MultiLabelClassifyResponse)
def classify_trained_batch(req: MultiLabelClassifyRequest):
    """Embed the email batch ONCE and score every requested trained label."""
    threshold = req.threshold if req.threshold is not None else config.LABEL_MODEL_THRESHOLD
    t0 = time.perf_counter()

    models: Dict[str, label_model.LabelModel] = {}
    missing: List[str] = []
    with _store_lock:
        for raw_id in req.label_ids:
            lid = raw_id.strip()
            if not lid:
                continue
            m = _trained.get(lid)
            if m is None:
                missing.append(lid)
            else:
                models[lid] = m

    payload = [e.model_dump() for e in req.emails]
    results_by_label: Dict[str, List[TrainedItemResult]] = {}
    if payload and models:
        vectors = label_model.embed_fields(payload)
        for lid, m in models.items():
            scored = m.predict_with_vectors(payload, vectors, threshold=threshold)
            results_by_label[lid] = [TrainedItemResult(**r) for r in scored]
    else:
        for lid in models:
            results_by_label[lid] = []

    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
    return MultiLabelClassifyResponse(
        results_by_label=results_by_label,
        missing_label_ids=missing,
        batch_size=len(payload),
        threshold_used=threshold,
        embed_and_score_ms=elapsed_ms,
    )
