import time
import asyncio
from datetime import datetime
from fastapi import FastAPI
from pydantic import BaseModel, Field
from prometheus_client import Counter, Histogram, make_asgi_app
from catboost import CatBoostClassifier
import asyncpg

DB_DSN = "postgresql://postgres:ml_local_2026@127.0.0.1:5434/bank_history_synthetic"

class ModelWrapper:
    def __init__(self):
        self.model = CatBoostClassifier()
        self.model.load_model("antifraud/model.cbm")
        with open("antifraud/features.txt", "r") as f:
            self.features = f.read().split("\n")
        self.version = "catboost-hybrid-v2.1"
        self.classes = self.model.classes_

model = ModelWrapper()
db_pool = None

SCORE_REQUESTS = Counter("antifraud_score_requests_total", "Total score requests", ["decision"])
SCORE_LATENCY = Histogram("antifraud_score_latency_seconds", "Score latency")

class ScoreRequest(BaseModel):
    transaction_id: str
    initiator_id: str
    from_account_id: str
    to_account_id: str
    amount: float = Field(gt=0)
    currency: str
    created_at: datetime
    model_config = {"protected_namespaces": ()}

class ScoreResponse(BaseModel):
    transaction_id: str
    fraud_score: float
    model_version: str
    decision: str
    model_config = {"protected_namespaces": ()}

app = FastAPI(title="Antifraud ML Service")
app.mount("/metrics", make_asgi_app())

@app.on_event("startup")
async def startup():
    global db_pool
    db_pool = await asyncpg.create_pool(DB_DSN, min_size=1, max_size=5)

@app.on_event("shutdown")
async def shutdown():
    if db_pool:
        await db_pool.close()

async def log_to_db(tx_id: str, score: float):
    try:
        async with db_pool.acquire() as conn:
            await conn.execute(
                "INSERT INTO ml.scoring_log (transfer_id, fraud_score, model_version) VALUES ($1, $2, $3)",
                tx_id, score, model.version
            )
    except Exception as e:
        print(f"DB log error: {e}")

def run_model(features):
    X = [[features[f] for f in model.features]]
    probas = model.model.predict_proba(X)[0]
    return sum(p for cls, p in zip(model.classes, probas) if cls != 'normal')

@app.get("/health")
def health(): return {"status": "ok"}

@app.get("/ready")
async def ready():
    """Проверка готовности: БД доступна, модель загружена"""
    try:
        async with db_pool.acquire() as conn:
            await conn.execute("SELECT 1")
        return {"status": "ready", "model_version": model.version}
    except Exception as e:
        return {"status": "not ready", "error": str(e)}

@app.post("/v1/score", response_model=ScoreResponse)
async def score(req: ScoreRequest):
    t0 = time.perf_counter()
    
    features = {
        "amount": req.amount,
        "is_new_payee": 1,
        "amount_zscore": 0.0,
        "tx_count_1h": 0,
        "tx_sum_24h": 0,
        "to_account_popularity": 0,
        "cust_avg_amount": req.amount
    }
    
    fraud_proba = await asyncio.to_thread(run_model, features)
    
    rule_score = 0.0
    if req.amount > 50000:
        rule_score += 0.3
    if req.created_at.hour in [0, 1, 2, 3, 4, 5]:
        rule_score += 0.2
    
    final_score = max(fraud_proba, rule_score)
    
    if final_score >= 0.8:
        decision = "DECLINE"
    elif final_score >= 0.4:
        decision = "REVIEW"
    else:
        decision = "APPROVE"
        
    latency_ms = (time.perf_counter() - t0) * 1000
    SCORE_LATENCY.observe(latency_ms / 1000)
    SCORE_REQUESTS.labels(decision=decision).inc()
    
    asyncio.create_task(log_to_db(req.transaction_id, final_score))
    
    return ScoreResponse(
        transaction_id=req.transaction_id,
        fraud_score=round(final_score, 4),
        model_version=model.version,
        decision=decision
    )
