from datetime import datetime, timezone
from uuid import UUID
import numpy as np
import pytest
from generators.income_generator import DEFAULT_MONTHLY_RANGES, IncomeConfig, generate_income_events

UTC = timezone.utc
START = datetime(2026, 9, 1, tzinfo=UTC)
END = datetime(2026, 11, 30, tzinfo=UTC)


def fixture():
    customers = [{'customer_id': UUID(int=i+1)} for i in range(4)]
    profiles = {c['customer_id']: p for c, p in zip(customers, ('ordinary', 'active', 'infrequent', 'large_transfers'))}
    accounts = [{'customer_id': c['customer_id'], 'account_id': UUID(int=i+11), 'status': 'ACTIVE',
                 'currency': 'RUB', 'account_created_at': datetime(2026, 1, 1, tzinfo=UTC)}
                for i, c in enumerate(customers)]
    return customers, accounts, profiles


def test_income_is_reproducible_in_range_and_independent_of_balances():
    customers, accounts, profiles = fixture()
    cfg = IncomeConfig(enrolled_probability=1, monthly_payment_probability=1)
    first = generate_income_events(customers, accounts, profiles, START, END, np.random.default_rng(42), cfg)
    for a in accounts:
        a['balance'] = -999  # synthetic generation must never inspect or respond to balances
    second = generate_income_events(customers[::-1], accounts[::-1], profiles, START, END, np.random.default_rng(42), cfg)
    assert first == second
    assert len(first) == 12
    by_id = {str(a['account_id']): profiles[a['customer_id']] for a in accounts}
    for e in first:
        assert START <= e['timestamp'] < END
        assert isinstance(e['amount_minor'], int)
        low, high = DEFAULT_MONTHLY_RANGES[by_id[e['to_account_id']]]
        assert low <= e['amount_minor'] <= high
        assert e['currency'] == 'RUB'
        assert e['income_type'] in ('salary', 'pension', 'external')
        assert 'is_fraud' not in e and 'scenario' not in e
    assert first == sorted(first, key=lambda e: (e['timestamp'], e['to_account_id']))


def test_created_date_and_disabled_accounts():
    customers, accounts, profiles = fixture()
    accounts[0]['account_created_at'] = datetime(2026, 10, 15, tzinfo=UTC)
    accounts[1]['status'] = 'BLOCKED'
    events = generate_income_events(customers, accounts, profiles, START, END,
                                    np.random.default_rng(4), IncomeConfig(enrolled_probability=1, monthly_payment_probability=1))
    assert all(e['to_account_id'] != str(accounts[1]['account_id']) for e in events)
    assert all(e['timestamp'] >= accounts[0]['account_created_at'] for e in events if e['to_account_id'] == str(accounts[0]['account_id']))


def test_configurable_ranges_and_no_enrollment():
    customers, accounts, profiles = fixture()
    cfg = IncomeConfig(monthly_ranges_minor={k: (10000, 10000) for k in DEFAULT_MONTHLY_RANGES}, enrolled_probability=1, monthly_payment_probability=1)
    events = generate_income_events(customers, accounts, profiles, START, END, np.random.default_rng(1), cfg)
    assert all(e['amount_minor'] == 10000 for e in events)
    assert generate_income_events(customers, accounts, profiles, START, END, np.random.default_rng(1), IncomeConfig(enrolled_probability=0)) == []


def test_invalid_config_and_non_utc_rejected():
    customers, accounts, profiles = fixture()
    with pytest.raises(ValueError):
        generate_income_events(customers, accounts, profiles, START, END, np.random.default_rng(1), IncomeConfig(monthly_payment_probability=2))
    with pytest.raises(ValueError):
        generate_income_events(customers, accounts, profiles, START.replace(tzinfo=None), END, np.random.default_rng(1))
