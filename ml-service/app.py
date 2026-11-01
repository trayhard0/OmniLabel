import time
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel

import embedder
import classifier

app = FastAPI(title="OmniLabel ML Service", version="3.0.0")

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

class ClassifyResponse(BaseModel):
    is_match: bool
    confidence: float
    source: str
    latency_ms: int

@app.on_event("startup")
def startup_event():
    try:
        print("[OmniLabel] Initializing local Sentence Transformer...")
        embedder.get_embedder()
        print("[OmniLabel] ML Service ready (pure Sentence-Transformer).")
    except Exception as e:
        print(f"[OmniLabel] Warning during startup: {e}")

@app.get("/health")
def health():
    return {
        "status": "ok",
        "service": "OmniLabel ML Service",
        "model": "all-MiniLM-L6-v2",
        "version": "3.0.0"
    }

@app.post("/classify", response_model=ClassifyResponse)
def classify_email(req: ClassifyRequest):
    start_time = time.time()
    text = f"{req.sender} {req.subject} {req.snippet}".strip()

    is_match, conf, source = classifier.zero_shot_predict(req.category_prompt, text)
    latency_ms = int((time.time() - start_time) * 1000)

    return ClassifyResponse(
        is_match=is_match,
        confidence=conf,
        source=source,
        latency_ms=latency_ms
    )
