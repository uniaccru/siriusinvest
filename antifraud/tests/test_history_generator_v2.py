from datetime import datetime, timezone
from decimal import Decimal
from uuid import UUID

import pytest
from pandas.testing import assert_frame_equal
from generators.history_generator import HistoryOptions
from generators.history_generator_v2 import generate_history_v2, save_history_v2
from generators.income_generator import IncomeConfig
from generators.validation_v2 import validate_history_v2, deterministic_digest_v2

START = datetime(2026, 9, 1, tzinfo=timezone.utc)
END = datetime(2026, 11, 30, tzinfo=timezone.utc)


def fixture():
    customers = [{'customer_id': UUID(int=i+1)} for i in range(8)]
    accounts = [dict(account_id=UUID(int=i+101), customer_id=customers[i]['customer_id'], number=f'{i+1:020d}',
                     balance=Decimal('100000.00'), currency='RUB', per_transfer_limit=Decimal('1000000'),
                     daily_limit=Decimal('2000000'), status='ACTIVE',
                     account_created_at=datetime(2026,1,1,tzinfo=timezone.utc)) for i in range(8)]
    system = dict(account_id=UUID(int=999), number='30100000000000000000', balance=Decimal('-800000.00'),
                  currency='RUB', per_transfer_limit=Decimal('1000000'), daily_limit=Decimal('2000000'),
                  status='ACTIVE', account_created_at=datetime(2025,1,1,tzinfo=timezone.utc))
    return customers, accounts, system


def frames(result):
    return result.transactions, result.labels, result.ledger, result.balances, result.incomes


def test_v2_reproducibility_balances_incomes_and_event_order(tmp_path):
    customers, accounts, system = fixture()
    options = HistoryOptions(count=250, fraud_count=5, start=START, end=END, progress_every=0)
    config = IncomeConfig(enrolled_probability=1.0, monthly_payment_probability=1.0)
    one = generate_history_v2(customers, accounts, system, options, config)
    two = generate_history_v2(customers[::-1], accounts[::-1], system, options, config)
    for a,b in zip(frames(one), frames(two), strict=True):
        assert_frame_equal(a,b)
    assert deterministic_digest_v2(*frames(one)) == deterministic_digest_v2(*frames(two))
    stats = validate_history_v2(*frames(one), expected_count=250, expected_fraud_count=5, start=START, end=END)
    assert len(one.incomes) == 24
    assert stats['operations'] == 250
    assert one.balances.initial_balance_minor.sum() == one.balances.final_balance_minor.sum() == 0
    assert set(one.incomes.transfer_id).isdisjoint(set(one.labels.transfer_id))
    assert 'scenario' not in one.transactions and 'is_fraud' not in one.transactions
    all_events = __import__('pandas').concat([one.transactions, one.incomes]).sort_values('event_sequence')
    assert all_events.timestamp.is_monotonic_increasing
    assert list(all_events.event_sequence) == list(range(len(all_events)))
    assert sum(one.balances.account_type == 'SYSTEM') == 1
    assert len(one.ledger) == 2 * (len(one.incomes) + (one.transactions.status == 'COMPLETED').sum())
    saved = save_history_v2(one, tmp_path, options, config)
    assert saved['count'] == 250
    with pytest.raises(FileExistsError):
        save_history_v2(one, tmp_path, options, config)


def test_v2_rejects_bad_snapshot():
    customers, accounts, system = fixture()
    system['balance'] = Decimal('0')
    with pytest.raises(ValueError, match='sum to zero'):
        generate_history_v2(customers, accounts, system, HistoryOptions(count=10, fraud_count=1))


def test_failed_payments_have_no_ledger_and_do_not_create_funds():
    customers, accounts, system = fixture()
    for a in accounts:
        a['balance'] = Decimal('0')
    system['balance'] = Decimal('0')
    options = HistoryOptions(count=50, fraud_count=5, progress_every=0)
    result = generate_history_v2(customers, accounts, system, options,
                                 IncomeConfig(enrolled_probability=0))
    assert result.incomes.empty and result.ledger.empty
    assert (result.transactions.status == 'FAILED').all()
    assert (result.balances.final_balance_minor == 0).all()
    validate_history_v2(*frames(result), expected_count=50, expected_fraud_count=5, start=START, end=END)
