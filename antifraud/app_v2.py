import time
from pathlib import Path
from fastapi import FastAPI
from pydantic import BaseModel
from catboost import CatBoostClassifier
import pandas as pd
from prometheus_client import Counter, Histogram, make_asgi_app

MODEL_PATH = Path(__file__).parent.parent / "models" / "catboost_recipient.cbm"
FEATURES = ["amount_numeric", "hour", "day_of_week", "has_previous_success"]
THRESHOLD = 0.01
MODEL_VERSION = "catboost-recipient-v1"

class ModelWrapper:
    def __init__(self):
        self.model = CatBoostClassifier()
        self.model.load_model(str(MODEL_PATH))

model_wrapper = ModelWrapper()

SCORE_REQUESTS = Counter("antifraud_v2_score_requests_total", "Total v2 score requests", ["decision"])
SCORE_LATENCY = Histogram("antifraud_v2_score_latency_seconds", "v2 Score latency")

app = FastAPI(title="Antifraud ML Service V2")
app.mount("/metrics", make_asgi_app())

class ScoreRequestV2(BaseModel):
    amount_numeric: float
    hour: int
    day_of_week: int
    has_previous_success: int

class ScoreResponseV2(BaseModel):
    score: float
    modelVersion: str

@app.get("/health")
def health():
    return {"status": "ok"}

@app.get("/ready")
def ready():
    if model_wrapper.model is not None:
        return {"status": "ready", "modelVersion": MODEL_VERSION}
    return {"status": "not ready"}

@app.post("/v2/score", response_model=ScoreResponseV2)
async def score_v2(req: ScoreRequestV2):
    t0 = time.perf_counter()
    
    df = pd.DataFrame([{
        "amount_numeric": req.amount_numeric,
        "hour": req.hour,
        "day_of_week": req.day_of_week,
        "has_previous_success": req.has_previous_success,
    }])[FEATURES]

    risk_score = float(model_wrapper.model.predict_proba(df)[0, 1])
    
    latency = (time.perf_counter() - t0)
    SCORE_LATENCY.observe(latency)
    
    decision = "SUSPICIOUS" if risk_score >= THRESHOLD else "NORMAL"
    SCORE_REQUESTS.labels(decision=decision).inc()

    return ScoreResponseV2(
        score=round(risk_score, 6),
        modelVersion=MODEL_VERSION
    )
