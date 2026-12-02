FROM python:3.11-slim

WORKDIR /app

# Устанавливаем системные зависимости (gcc нужен для сборки некоторых пакетов)
RUN apt-get update && apt-get install -y --no-install-recommends \
    gcc \
    && rm -rf /var/lib/apt/lists/*

# Копируем зависимости из папки antifraud
COPY antifraud/requirements.txt .

RUN pip install --no-cache-dir -r requirements.txt

# Копируем только код (модель придет через volume)
COPY antifraud/ ./antifraud/

EXPOSE 8001

CMD ["uvicorn", "antifraud.app_v2:app", "--host", "0.0.0.0", "--port", "8001"]
