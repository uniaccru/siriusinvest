import pandas as pd
import numpy as np
from sqlalchemy import create_engine

DB_URL = "postgresql://postgres:ml_local_2026@127.0.0.1:5434/bank_history_synthetic"
engine = create_engine(DB_URL)

def build_offline_features():
    print("Загрузка данных...")
    query = """
    SELECT 
        t.id, t.initiator_id, t.to_account_id, t.amount::float, t.created_at,
        f.is_fraud, f.scenario
    FROM public.transfers t
    JOIN ml.fraud_labels f ON t.id = f.transfer_id
    ORDER BY t.created_at ASC
    """
    df = pd.read_sql(query, engine)
    print(f"Загружено {len(df)} транзакций.")

    df = df.sort_values('created_at').reset_index(drop=True)

    # Признаки
    df['is_new_payee'] = (df.groupby(['initiator_id', 'to_account_id']).cumcount() == 0).astype(int)
    df['cust_avg_amount'] = df.groupby('initiator_id')['amount'].transform(lambda x: x.shift(1).expanding().mean())
    df['cust_std_amount'] = df.groupby('initiator_id')['amount'].transform(lambda x: x.shift(1).expanding().std())
    df['cust_std_amount'] = df['cust_std_amount'].fillna(1.0)
    df['amount_zscore'] = (df['amount'] - df['cust_avg_amount']) / df['cust_std_amount']
    
    df_temp = df.set_index('created_at')
    df['tx_count_1h'] = df_temp.groupby('initiator_id')['amount'].rolling('1h').count().values - 1
    df['tx_sum_24h'] = df_temp.groupby('initiator_id')['amount'].rolling('24h').sum().values - df['amount'].values
    df['to_account_popularity'] = df.groupby('to_account_id').cumcount()

    df['tx_count_1h'] = df['tx_count_1h'].fillna(0)
    df['tx_sum_24h'] = df['tx_sum_24h'].fillna(0)
    df['cust_avg_amount'] = df['cust_avg_amount'].fillna(df['amount'])
    df['amount_zscore'] = df['amount_zscore'].fillna(0)

    features_to_save = [
        'id', 'is_fraud', 'scenario', 'amount', 'is_new_payee', 
        'amount_zscore', 'tx_count_1h', 'tx_sum_24h', 'to_account_popularity', 'cust_avg_amount'
    ]
    
    df[features_to_save].to_csv("antifraud/offline_features.csv", index=False)
    print("✅ Данные с scenario сохранены в antifraud/offline_features.csv")

if __name__ == "__main__":
    build_offline_features()
