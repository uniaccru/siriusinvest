import pandas as pd
from catboost import CatBoostClassifier
from sklearn.model_selection import train_test_split
from sklearn.metrics import classification_report
import numpy as np

def train_model():
    df = pd.read_csv("antifraud/offline_features.csv")
    
    # Создаем таргет: 0 = normal, 1..5 = сценарии
    df['target'] = df['scenario'].fillna('normal')
    scenarios = ['normal', 'account_takeover', 'money_mule', 'new_payee_fraud', 'rapid_transfers', 'unusual_amount']
    
    # Проверяем, какие сценарии есть в данных
    available = [s for s in scenarios if s in df['target'].unique()]
    print(f"Найдены классы: {available}")
    
    X = df[['amount', 'is_new_payee', 'amount_zscore', 'tx_count_1h', 'tx_sum_24h', 'to_account_popularity', 'cust_avg_amount']]
    y = df['target']

    X_train, X_test, y_train, y_test = train_test_split(X, y, test_size=0.2, random_state=42, stratify=y)

    print("Обучение мультиклассовой модели CatBoost...")
    model = CatBoostClassifier(
        iterations=200,
        learning_rate=0.1,
        depth=6,
        loss_function='MultiClass',
        random_seed=42,
        verbose=50
    )

    model.fit(X_train, y_train, eval_set=(X_test, y_test))

    preds = model.predict(X_test)
    print("\nОтчет по сценариям:")
    print(classification_report(y_test, preds))

    # Сохраняем модель и список классов
    model.save_model("antifraud/model.cbm")
    with open("antifraud/features.txt", "w") as f:
        f.write("\n".join(X.columns))
    
    print("✅ Мультиклассовая модель сохранена!")
    print("Теперь сервис будет выдавать риск как сумму вероятностей всех фрод-сценариев.")

if __name__ == "__main__":
    train_model()
