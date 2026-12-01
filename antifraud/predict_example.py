from pathlib import Path

import pandas as pd
from catboost import CatBoostClassifier


# Путь к модели относительно этого файла
MODEL_PATH = Path(__file__).parent / "models" / "catboost_recipient.cbm"

# Признаки должны идти в том же порядке, что при обучении
FEATURES = [
    "amount_numeric",
    "hour",
    "day_of_week",
    "has_previous_success",
]

# Учебный порог, выбранный на проверочной выборке
THRESHOLD = 0.01


def load_model():
    """Загружает сохранённую модель."""
    model = CatBoostClassifier()
    model.load_model(str(MODEL_PATH))
    return model


def predict_transfer(model, amount, hour, day_of_week, has_previous_success):
    """Возвращает оценку риска по подготовленным признакам перевода."""
    transfer = pd.DataFrame([{
        "amount_numeric": amount,
        "hour": hour,
        "day_of_week": day_of_week,
        "has_previous_success": has_previous_success,
    }])[FEATURES]

    risk_score = float(model.predict_proba(transfer)[0, 1])

    return {
        "risk_score": risk_score,
        "suspicious": risk_score >= THRESHOLD,
    }


if __name__ == "__main__":
    model = load_model()

    # Пример: 5 000 рублей, понедельник, 14:00 UTC,
    # успешных переводов этому получателю раньше не было
    result = predict_transfer(
        model=model,
        amount=5000,
        hour=14,
        day_of_week=0,
        has_previous_success=0,
    )

    print(result)