"""Scoring service for the four-feature recipient model."""

from contextlib import asynccontextmanager
from pathlib import Path
import os
import time

import pandas as pd
from catboost import CatBoostClassifier
from fastapi import FastAPI, HTTPException, Request
from prometheus_client import CollectorRegistry, Counter, Histogram, make_asgi_app
from pydantic import BaseModel, ConfigDict, Field


FEATURES = ['amount_numeric', 'hour', 'day_of_week', 'has_previous_success']
MODEL_VERSION = 'catboost-recipient-v1'


class ScoreRequestV2(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    amount_numeric: float = Field(gt=0, allow_inf_nan=False)
    hour: int = Field(ge=0, le=23)
    day_of_week: int = Field(ge=0, le=6)
    has_previous_success: int = Field(ge=0, le=1)


class ScoreResponseV2(BaseModel):
    score: float = Field(ge=0, le=1, allow_inf_nan=False)
    modelVersion: str


def create_app(model_path: Path | None = None) -> FastAPI:
    path = model_path or Path(os.environ.get(
        'MODEL_PATH', str(Path(__file__).resolve().parent / 'models' / 'catboost_recipient.cbm')
    ))
    registry = CollectorRegistry()
    count = Counter('antifraud_v2_score_requests_total', 'Successful scoring requests', registry=registry)
    latency = Histogram('antifraud_v2_score_latency_seconds', 'Model scoring duration', registry=registry)

    @asynccontextmanager
    async def lifespan(app):
        model = CatBoostClassifier()
        model.load_model(str(path))
        if model.feature_names_ != FEATURES or list(model.classes_) != [False, True]:
            raise ValueError('Expected the four-feature binary recipient model')
        # Warm up before readiness is exposed to the bank.
        model.predict_proba(pd.DataFrame([[5000, 14, 0, 0]], columns=FEATURES), thread_count=1)
        app.state.model = model
        yield
        app.state.model = None

    app = FastAPI(title='Recipient antifraud scoring', lifespan=lifespan)
    app.mount('/metrics', make_asgi_app(registry=registry))

    @app.get('/health')
    def health():
        return {'status': 'ok'}

    @app.get('/ready')
    def ready(request: Request):
        if getattr(request.app.state, 'model', None) is None:
            raise HTTPException(status_code=503, detail='Model is not loaded')
        return {'status': 'ready', 'modelVersion': MODEL_VERSION}

    @app.post('/v2/score', response_model=ScoreResponseV2)
    def score(req: ScoreRequestV2, request: Request):
        started = time.perf_counter()
        frame = pd.DataFrame([req.model_dump()], columns=FEATURES)
        value = float(request.app.state.model.predict_proba(frame, thread_count=1)[0, 1])
        result = ScoreResponseV2(score=value, modelVersion=MODEL_VERSION)
        latency.observe(time.perf_counter() - started)
        count.inc()
        return result

    return app


app = create_app()
