from datetime import datetime, timezone
from decimal import Decimal
from uuid import UUID
import pandas as pd
import pytest
from pandas.testing import assert_frame_equal
from generators.history_generator import HistoryOptions, generate_history, save_history
from generators.validation import validate_history

START = datetime(2026, 9, 1, tzinfo=timezone.utc)
END = datetime(2026, 11, 30, tzinfo=timezone.utc)


def inputs(balance='100000.00', limit='100000.00'):
    customers = [{'customer_id': UUID(int=i + 1)} for i in range(4)]
    accounts = [dict(account_id=UUID(int=i + 100), customer_id=customers[i]['customer_id'],
                     number=f'{i + 1:020d}', balance=Decimal(balance), currency='RUB',
                     per_transfer_limit=Decimal(limit), daily_limit=Decimal(limit), status='ACTIVE',
                     account_created_at=datetime(2026, 1, 1, tzinfo=timezone.utc)) for i in range(4)]
    return customers, accounts


def test_reproducibility_and_integrity(tmp_path):
    customers, accounts = inputs()
    options = HistoryOptions(count=200, fraud_count=20, start=START, end=END, progress_every=0)
    frames = generate_history(customers, accounts, options)
    again = generate_history(list(reversed(customers)), list(reversed(accounts)), options)
    for first, second in zip(frames, again, strict=True):
        assert_frame_equal(first, second)
    metrics = validate_history(*frames, expected_count=200, expected_fraud_count=20, start=START, end=END)
    assert metrics['operations'] == 200 and metrics['fraud'] == 20
    assert 'is_fraud' not in frames[0] and 'scenario' not in frames[0]
    assert len(frames[2]) == 2 * (frames[0].status == 'COMPLETED').sum()
    metadata = save_history(frames, tmp_path, options)
    assert len(metadata['content_sha256']) == 64
    assert len(pd.read_parquet(tmp_path / 'transactions.parquet')) == 200
    with pytest.raises(FileExistsError):
        save_history(frames, tmp_path, options)


def test_failures_do_not_change_money_or_create_entries():
    customers, accounts = inputs(balance='0.00')
    options = HistoryOptions(count=25, fraud_count=3, start=START, end=END, progress_every=0)
    frames = generate_history(customers, accounts, options)
    assert not (frames[0].status == 'COMPLETED').any()
    assert frames[2].empty
    assert (frames[3].final_balance_minor == 0).all()
    validate_history(*frames, expected_count=25, expected_fraud_count=3, start=START, end=END)


def test_account_status_and_opening_date_filter():
    customers, accounts = inputs()
    accounts[0]['status'] = 'BLOCKED'
    accounts[1]['account_created_at'] = END
    frames = generate_history(customers, accounts, HistoryOptions(count=30, fraud_count=0, start=START, end=END, progress_every=0))
    allowed = {str(accounts[2]['account_id']), str(accounts[3]['account_id'])}
    assert set(frames[0].from_account_id) <= allowed
    assert set(frames[0].to_account_id) <= allowed
