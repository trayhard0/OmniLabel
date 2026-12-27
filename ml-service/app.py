from contextlib import asynccontextmanager
from typing import List
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

import embedder
import classifier

@asynccontextmanager
async def lifespan(app: FastAPI):
    try:
        print("[OmniLabel] Initializing local Sentence Transformer, Negative Anchors & State Vectors...")
        embedder.get_embedder()
        classifier.get_negative_vectors()
        classifier.get_state_vectors()
        print("[OmniLabel] ML Service ready (Dynamic Metadata Affinity + Pragmatic State Projection).")
    except Exception as e:
        print(f"[OmniLabel] Warning during startup: {e}")
    yield

app = FastAPI(title="OmniLabel ML Service", version="3.2.0", lifespan=lifespan)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

class ClassifyRequest(BaseModel):
    category_prompt: str
    sender: str = ""
    subject: str = ""
    snippet: str = ""
    label_id: str = ""
    is_promotional: bool = False

class ClassifyResponse(BaseModel):
    is_match: bool

class BatchEmailItem(BaseModel):
    id: str = ""
    sender: str = ""
    subject: str = ""
    snippet: str = ""
    is_promotional: bool = False

class BatchClassifyRequest(BaseModel):
    label_id: str = ""
    category_prompt: str
    emails: List[BatchEmailItem]

class BatchItemResult(BaseModel):
    id: str
    is_match: bool
    effective_score: float = 0.0
    raw_similarity: float = 0.0
    negative_similarity: float = 0.0
    is_noise: bool = False
    promo_affinity: float = 0.0
    state_bias: float = 0.0

class BatchClassifyResponse(BaseModel):
    results: List[BatchItemResult]
    batch_size: int

@app.get("/health")
def health():
    return {
        "status": "ok",
        "service": "OmniLabel ML Service",
        "model": "all-MiniLM-L6-v2",
        "engine": "dynamic-metadata-pragmatic-state",
        "version": "3.2.0"
    }

@app.post("/classify", response_model=ClassifyResponse)
def classify_email(req: ClassifyRequest):
    is_match = classifier.zero_shot_predict(
        req.category_prompt,
        req.sender,
        req.subject,
        req.snippet,
        req.is_promotional
    )
    return ClassifyResponse(is_match=is_match)

@app.post("/classify-batch", response_model=BatchClassifyResponse)
def classify_batch_endpoint(req: BatchClassifyRequest):
    emails_payload = [e.dict() for e in req.emails]
    results = classifier.classify_batch(req.category_prompt, emails_payload)

    return BatchClassifyResponse(
        results=[BatchItemResult(**r) for r in results],
        batch_size=len(results)
    )

import label_model

class TrainLabelRequest(BaseModel):
    label_id: str
    positives: List[BatchEmailItem]
    negatives: List[BatchEmailItem]

class TrainedClassifyRequest(BaseModel):
    label_id: str
    emails: List[BatchEmailItem]
    threshold: float = 0.5

_trained = {}

@app.post("/train-label")
def train_label(req: TrainLabelRequest):
    model = label_model.LabelModel().train(
        [e.dict() for e in req.positives], [e.dict() for e in req.negatives])
    _trained[req.label_id] = model
    return {"label_id": req.label_id, "positives": len(req.positives),
            "negatives": len(req.negatives)}

@app.post("/classify-trained")
def classify_trained(req: TrainedClassifyRequest):
    model = _trained.get(req.label_id)
    if model is None:
        return {"results": [], "batch_size": 0, "error": "label not trained"}
    results = model.predict([e.dict() for e in req.emails], req.threshold)
    return {"results": results, "batch_size": len(results)}
