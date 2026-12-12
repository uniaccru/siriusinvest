"""Independent financial validation of client and income events in a single timeline."""
from __future__ import annotations

from datetime import datetime
import numpy as np
import pandas as pd
from pandas.api.types import is_bool_dtype
from generators.validation import HistoryValidationError, _columns, _money, _require, _utc


def validate_history_v2(transactions: pd.DataFrame, labels: pd.DataFrame,
                        ledger: pd.DataFrame, balances: pd.DataFrame,
                        incomes: pd.DataFrame, *, expected_count: int,
                        expected_fraud_count: int, start: datetime | str,
                        end: datetime | str) -> dict:
    """Verify all event links and replay the per-account balance including the system account."""
    event_cols = {'transfer_id', 'timestamp', 'event_sequence', 'from_account_id',
                  'to_account_id', 'currency', 'amount_minor', 'status'}
    _columns(transactions, event_cols, 'transactions')
    _columns(incomes, event_cols | {'income_type'}, 'income_transfers')
    _columns(labels, {'transfer_id', 'is_fraud', 'scenario'}, 'labels')
    for frame, name in [(transactions, 'transactions'), (incomes, 'incomes'), (ledger, 'ledger'), (balances, 'balances')]:
        _require(not ({'is_fraud', 'scenario'} & set(frame.columns)), f'{name}: fraud labels leaked')
    _columns(ledger, {'transfer_id', 'timestamp', 'event_sequence', 'account_id',
                      'direction', 'amount_minor', 'balance_after_minor'}, 'ledger')
    _columns(balances, {'account_id', 'account_type', 'currency', 'account_status',
                        'account_created_at', 'initial_balance_minor', 'final_balance_minor',
                        'per_transfer_limit_minor', 'daily_limit_minor'}, 'balances')
    _require(expected_count >= 0 and 0 <= expected_fraud_count <= expected_count, 'invalid expected counts')
    _require(len(transactions) == expected_count and len(labels) == expected_count, 'incorrect transaction count')
    _require(not balances.account_id.isna().any() and not balances.account_id.duplicated().any(), 'duplicate account')
    _require(not balances[['account_type', 'currency', 'account_status']].isna().any().any(), 'missing account attributes')
    _require(bool(balances.account_type.isin(['CUSTOMER', 'SYSTEM']).all()), 'unknown account type')
    _require(int(balances.account_type.eq('SYSTEM').sum()) == 1, 'need exactly one system account')
    for frame, col, name in [(transactions,'transfer_id','transactions'), (incomes,'transfer_id','incomes'),
                              (labels,'transfer_id','labels')]:
        _require(not frame[col].isna().any() and not frame[col].duplicated().any(), f'{name}: duplicate id')
    _require(set(transactions.transfer_id).isdisjoint(set(incomes.transfer_id)), 'income and customer IDs overlap')
    _require(set(transactions.transfer_id) == set(labels.transfer_id), 'label identities do not match')
    _require(is_bool_dtype(labels.is_fraud.dtype) and not labels.is_fraud.isna().any(), 'is_fraud must be boolean')
    _require(int(labels.is_fraud.sum()) == expected_fraud_count, 'incorrect fraud count')
    _require(not labels.loc[labels.is_fraud, 'scenario'].isna().any(), 'fraud scenario missing')
    _require(not labels.loc[~labels.is_fraud, 'scenario'].notna().any(), 'normal scenario not null')
    for frame, name in [(transactions,'transactions'),(incomes,'incomes'),(ledger,'ledger')]:
        _utc(frame, 'timestamp', name)
        _money(frame, 'event_sequence', name)
        _money(frame, 'amount_minor', name)
    _utc(balances, 'account_created_at', 'balances')
    for col in ('initial_balance_minor', 'final_balance_minor', 'per_transfer_limit_minor', 'daily_limit_minor'):
        _money(balances, col, 'balances')
    _money(ledger, 'balance_after_minor', 'ledger')
    _require(bool((balances[['per_transfer_limit_minor', 'daily_limit_minor']] >= 0).all().all()), 'negative limit')
    client = balances.account_type.eq('CUSTOMER')
    _require(bool((balances.loc[client, ['initial_balance_minor','final_balance_minor']] >= 0).all().all()), 'negative customer balance')
    _require(not ledger[['transfer_id','account_id','direction']].isna().any().any(), 'missing ledger identifier')
    _require(not ledger.duplicated(['transfer_id','direction']).any(), 'duplicate ledger direction')
    _require(bool(ledger.direction.isin(['DEBIT','CREDIT']).all()), 'invalid ledger direction')
    for frame, name in [(transactions,'transactions'), (incomes,'incomes')]:
        _require(not frame[list(event_cols)].isna().any().any(), f'{name}: null event field')
        _require(bool((frame.amount_minor > 0).all()), f'{name}: non-positive amount')
        _require(bool((frame.from_account_id != frame.to_account_id).all()), f'{name}: self transfer')
        _require(frame.event_sequence.is_monotonic_increasing, f'{name}: out-of-order sequence')
    _require(bool(transactions.status.isin(['COMPLETED','FAILED','REJECTED']).all()), 'unknown customer status')
    _require(bool(incomes.status.eq('COMPLETED').all()), 'income must be completed')
    if 'failure_reason' in transactions:
        _require(not transactions.loc[transactions.status.eq('COMPLETED'),'failure_reason'].notna().any(), 'completed with failure reason')
        _require(not transactions.loc[~transactions.status.eq('COMPLETED'),'failure_reason'].isna().any(), 'failure reason missing')
    events = pd.concat([transactions[list(event_cols)], incomes[list(event_cols)]], ignore_index=True)
    events = events.sort_values('event_sequence', kind='stable').reset_index(drop=True)
    _require(np.array_equal(events.event_sequence.to_numpy(), np.arange(len(events))), 'event sequence not contiguous')
    _require(events.timestamp.is_monotonic_increasing, 'event timeline not chronological')
    start_ts, end_ts = pd.Timestamp(start), pd.Timestamp(end)
    _require(start_ts.tzinfo is not None and end_ts.tzinfo is not None and start_ts < end_ts, 'invalid time interval')
    _require(bool(((events.timestamp >= start_ts.tz_convert('UTC')) & (events.timestamp < end_ts.tz_convert('UTC'))).all()), 'event outside interval')
    indexed = balances.set_index('account_id')
    for col in ('from_account_id','to_account_id'):
        _require(events[col].isin(indexed.index).all(), 'unknown account')
        _require(events[col].map(indexed.currency).eq(events.currency).all(), 'currency mismatch')
        _require(events[col].map(indexed.account_status).eq('ACTIVE').all(), 'inactive account used')
        _require(events.timestamp.ge(events[col].map(indexed.account_created_at)).all(), 'account used before opening')
    _require(transactions.from_account_id.map(indexed.account_type).eq('CUSTOMER').all()
             and transactions.to_account_id.map(indexed.account_type).eq('CUSTOMER').all(), 'client transfer is not customer-to-customer')
    _require(incomes.from_account_id.map(indexed.account_type).eq('SYSTEM').all()
             and incomes.to_account_id.map(indexed.account_type).eq('CUSTOMER').all(), 'income must be system-to-customer')
    accepted = transactions.loc[transactions.status.eq('COMPLETED')]
    if not accepted.empty:
        _require(accepted.amount_minor.le(accepted.from_account_id.map(indexed.per_transfer_limit_minor)).all(), 'per-transfer limit exceeded')
        days = accepted.timestamp.dt.floor('D')
        cumulative = accepted.groupby([accepted.from_account_id, days], sort=False).amount_minor.cumsum()
        _require(cumulative.le(accepted.from_account_id.map(indexed.daily_limit_minor)).all(), 'daily limit exceeded')
    completed = events.loc[events.status.eq('COMPLETED')]
    _require(len(ledger) == 2 * len(completed), 'completed events need two entries')
    matched = ledger.merge(completed, on='transfer_id', how='left', suffixes=('_entry','_event'), validate='many_to_one')
    _require(not matched.event_sequence_event.isna().any(), 'entry for unknown or failed event')
    _require(matched.event_sequence_entry.eq(matched.event_sequence_event).all(), 'ledger sequence mismatch')
    _require(matched.timestamp_entry.eq(matched.timestamp_event).all(), 'ledger timestamp mismatch')
    _require(matched.amount_minor_entry.eq(matched.amount_minor_event).all(), 'ledger amount mismatch')
    expected_account = matched.from_account_id.where(matched.direction.eq('DEBIT'), matched.to_account_id)
    _require(matched.account_id.eq(expected_account).all(), 'ledger account or direction mismatch')
    max_initial = max((abs(int(x)) for x in balances.initial_balance_minor), default=0)
    _require(max_initial + sum(map(int, events.amount_minor)) <= np.iinfo(np.int64).max, 'integer overflow risk')
    matched = matched.sort_values('event_sequence_entry', kind='stable')
    matched['delta'] = matched.amount_minor_entry.where(matched.direction.eq('CREDIT'), -matched.amount_minor_entry)
    initial = indexed.initial_balance_minor
    if not matched.empty:
        after = matched.account_id.map(initial) + matched.groupby('account_id', sort=False).delta.cumsum()
        _require(after.eq(matched.balance_after_minor).all(), 'balance_after mismatch')
        customer_entries = matched.account_id.map(indexed.account_type).eq('CUSTOMER')
        _require(after.loc[customer_entries].ge(0).all(), 'negative intermediate customer balance')
        change = matched.groupby('account_id', sort=False).delta.sum()
    else:
        change = pd.Series(dtype='int64')
    expected_final = initial + change.reindex(initial.index, fill_value=0)
    _require(expected_final.eq(indexed.final_balance_minor).all(), 'final balance mismatch')
    for currency, group in balances.groupby('currency'):
        initial_total = sum(map(int, group.initial_balance_minor))
        final_total = sum(map(int, group.final_balance_minor))
        _require(initial_total == 0 and final_total == 0, f'currency {currency}: funds not zero')
    return {'operations': len(transactions), 'fraud': int(labels.is_fraud.sum()),
            'completed': len(accepted), 'incomes': len(incomes),
            'ledger_entries': len(ledger), 'accounts': len(balances)}


def deterministic_digest_v2(transactions: pd.DataFrame, labels: pd.DataFrame,
                            ledger: pd.DataFrame, balances: pd.DataFrame,
                            incomes: pd.DataFrame) -> str:
    """Digest ordered logical data; CSV canonicalization is version-dependent."""
    from generators.validation import _DigestWriter
    writer = _DigestWriter()
    for name, frame in [('transactions', transactions), ('labels', labels), ('ledger', ledger),
                        ('balances', balances), ('incomes', incomes)]:
        writer.write(f'\n---{name}---\n')
        frame.to_csv(writer, index=False, lineterminator='\n')
    return writer.digest.hexdigest()
