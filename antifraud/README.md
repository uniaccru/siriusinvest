# Antifraud ML Service

## Запуск
1. Установите зависимости: `pip install -r requirements.txt`
2. Запустите PostgreSQL и Redis (см. docker-compose.ml.yml)
3. Запустите сервис: `uvicorn antifraud.app:app --port 8000`
4. Swagger: http://localhost:8000/docs
5. Метрики: http://localhost:8000/metrics

## Эндпоинты
- `POST /v1/score` — оценка риска транзакции (0.0 - 1.0)
- `GET /health` — проверка жизни
- `GET /ready` — проверка готовности (БД + модель)
- `GET /metrics` — метрики Prometheus

## Модель
- CatBoost (.cbm), гибридная схема: ML + бизнес-правила.
- Признаки: сумма, z-score, скорость (tx_count_1h), новизна получателя.
