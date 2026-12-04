FROM python:3.15-slim
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 && rm -rf /var/lib/apt/lists/*
COPY antifraud/requirements-service.txt ./requirements.txt
RUN pip install --no-cache-dir -r requirements.txt
COPY antifraud/app_v2.py ./antifraud/app_v2.py
RUN useradd --system --uid 1001 --no-create-home ml
USER ml
EXPOSE 8001
CMD ["uvicorn", "antifraud.app_v2:app", "--host", "0.0.0.0", "--port", "8001"]
