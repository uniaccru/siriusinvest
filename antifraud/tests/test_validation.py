import pandas as pd
import pytest
from generators.validation import HistoryValidationError, deterministic_digest, validate_history

START = '2026-09-01T00:00:00Z'
END = '2026-11-30T00:00:00Z'


def data():
    timestamps = pd.to_datetime(['2026-09-01T01:00:00Z', '2026-09-01T02:00:00Z', '2026-09-01T03:00:00Z'], utc=True)
    t = pd.DataFrame([
        ('1', timestamps[0], 'A', 'B', 300, 'RUB', 'COMPLETED'),
        ('2', timestamps[1], 'B', 'C', 500, 'RUB', 'COMPLETED'),
        ('3', timestamps[2], 'A', 'C', 900, 'RUB', 'REJECTED'),
    ], columns=['transfer_id', 'timestamp', 'from_account_id', 'to_account_id', 'amount_minor', 'currency', 'status'])
    labels = pd.DataFrame([('1', False, None), ('2', True, 'account_takeover'), ('3', False, None)], columns=['transfer_id', 'is_fraud', 'scenario'])
    ledger = pd.DataFrame([
        ('1', timestamps[0], 'A', 'DEBIT', 300, 700), ('1', timestamps[0], 'B', 'CREDIT', 300, 1300),
        ('2', timestamps[1], 'B', 'DEBIT', 500, 800), ('2', timestamps[1], 'C', 'CREDIT', 500, 1500),
    ], columns=['transfer_id', 'timestamp', 'account_id', 'direction', 'amount_minor', 'balance_after_minor'])
    balances = pd.DataFrame([('A', 1000, 700, 'RUB'), ('B', 1000, 800, 'RUB'), ('C', 1000, 1500, 'RUB')], columns=['account_id', 'initial_balance_minor', 'final_balance_minor', 'currency'])
    return t, labels, ledger, balances


def check(t, labels, ledger, balances):
    return validate_history(t, labels, ledger, balances, expected_count=3, expected_fraud_count=1, start=START, end=END)


def test_valid_dataset_and_deterministic_digest():
    frames = data()
    assert check(*frames)['completed'] == 2
    assert deterministic_digest(*frames) == deterministic_digest(*data())
    frames[0].loc[0, 'amount_minor'] += 1
    assert deterministic_digest(*frames) != deterministic_digest(*data())


@pytest.mark.parametrize('which,column,value', [
    (0, 'amount_minor', 301), (0, 'from_account_id', 'C'),
    (0, 'currency', 'USD'), (1, 'is_fraud', True),
    (2, 'amount_minor', 301), (2, 'balance_after_minor', 699),
    (2, 'account_id', 'C'), (3, 'final_balance_minor', 699),
])
def test_detects_mismatches(which, column, value):
    frames = data()
    frames[which].loc[0, column] = value
    with pytest.raises(HistoryValidationError):
        check(*frames)


def test_rejects_nonchronological_and_outside_interval():
    t, labels, ledger, balances = data()
    with pytest.raises(HistoryValidationError, match='chronological'):
        check(t.iloc[::-1], labels, ledger, balances)
    t.loc[2, 'timestamp'] = pd.Timestamp(END)
    with pytest.raises(HistoryValidationError, match='outside interval'):
        check(t, labels, ledger, balances)


def test_rejects_naive_datetime():
    t, labels, ledger, balances = data()
    t['timestamp'] = t.timestamp.dt.tz_localize(None)
    with pytest.raises(HistoryValidationError, match='UTC'):
        check(t, labels, ledger, balances)


def test_rejects_money_float():
    t, labels, ledger, balances = data()
    t['amount_minor'] = t.amount_minor.astype(float)
    with pytest.raises(HistoryValidationError, match='integer'):
        check(t, labels, ledger, balances)


def test_rejects_missing_ledger_entry():
    t, labels, ledger, balances = data()
    with pytest.raises(HistoryValidationError, match='two entries'):
        check(t, labels, ledger.iloc[:-1], balances)


def test_checks_optional_admission_rules():
    t, labels, ledger, balances = data()
    balances['account_status'] = 'ACTIVE'
    balances['account_created_at'] = pd.to_datetime(['2026-08-01T00:00:00Z'] * 3, utc=True)
    balances['per_transfer_limit_minor'] = [300, 500, 300]
    balances['daily_limit_minor'] = [300, 500, 300]
    assert check(t, labels, ledger, balances)['completed'] == 2
    for column, value, error in [
        ('account_status', 'BLOCKED', 'inactive'),
        ('account_created_at', pd.Timestamp('2026-10-01', tz='UTC'), 'before creation'),
        ('per_transfer_limit_minor', 299, 'per-transfer'),
        ('daily_limit_minor', 299, 'daily limit'),
    ]:
        altered = balances.copy()
        altered.loc[0, column] = value
        with pytest.raises(HistoryValidationError, match=error):
            check(t, labels, ledger, altered)


def test_cumulative_daily_limit():
    t, labels, ledger, balances = data()
    # The first and second payments originate from different accounts. Make the
    # second source A and provide ledger/balances consistent with that sequence.
    t.loc[1, 'from_account_id'] = 'A'
    ledger.loc[2, 'account_id'] = 'A'
    ledger.loc[2, 'balance_after_minor'] = 200
    balances.loc[0, 'final_balance_minor'] = 200
    balances.loc[1, 'final_balance_minor'] = 1300
    balances['daily_limit_minor'] = [700, 1000, 1000]
    with pytest.raises(HistoryValidationError, match='daily limit'):
        check(t, labels, ledger, balances)
