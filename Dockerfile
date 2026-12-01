FROM python:3.11-slim

WORKDIR /app

# Устанавливаем системные зависимости
RUN apt-get update && apt-get install -y --no-install-recommends \
    gcc \
    && rm -rf /var/lib/apt/lists/*

# Копируем requirements
COPY requirements.txt .

# Устанавливаем Python-зависимости
RUN pip install --no-cache-dir -r requirements.txt

# Копируем код и модель
COPY antifraud/ ./antifraud/

# Открываем порт
EXPOSE 8000

# Запускаем сервер (без --reload для продакшена)
CMD ["uvicorn", "antifraud.app:app", "--host", "0.0.0.0", "--port", "8000"]
