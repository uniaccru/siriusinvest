"""Offline synthetic payment simulation; this module never writes to the bank."""
from __future__ import annotations

import argparse
from collections import defaultdict
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from decimal import Decimal
import json
from pathlib import Path
import sys
from uuid import UUID, uuid5

import numpy as np
import pandas as pd

from generators.profiles import assign_profiles
from generators.normal_generator import activity_weights, sample_amount_minor, sample_times
from generators.fraud_generator import draw_scenarios, fraud_parameters
from generators.validation import validate_history, deterministic_digest

UTC = timezone.utc
DEFAULT_START = datetime(2026, 9, 1, tzinfo=UTC)
DEFAULT_END = datetime(2026, 11, 30, tzinfo=UTC)
NAMESPACE = UUID('d2c63a2f-2acf-4c0a-a19e-bcb7462e616e')


def parse_utc(value: str) -> datetime:
    try:
        d = datetime.fromisoformat(value.replace('Z', '+00:00'))
    except ValueError as exc:
        raise argparse.ArgumentTypeError('Expected ISO-8601 timestamp with timezone') from exc
    if d.tzinfo is None or d.utcoffset() != timedelta(0):
        raise argparse.ArgumentTypeError('Timestamp must be UTC')
    return d.astimezone(UTC)


def minor(value) -> int:
    result = Decimal(str(value)) * 100
    if not result.is_finite() or result != result.to_integral_value():
        raise ValueError('Monetary values must have at most two decimal places')
    return int(result)


@dataclass(frozen=True)
class HistoryOptions:
    count: int = 500_000
    fraud_count: int = 5_000
    start: datetime = DEFAULT_START
    end: datetime = DEFAULT_END
    seed: int = 42
    progress_every: int = 10_000

    def validate(self):
        if self.count <= 0 or not 0 <= self.fraud_count <= self.count:
            raise ValueError('Require count > 0 and 0 <= fraud_count <= count')
        if self.start.tzinfo is None or self.end.tzinfo is None or self.start.utcoffset() != timedelta(0) or self.end.utcoffset() != timedelta(0) or self.start >= self.end:
            raise ValueError('Require a nonempty UTC period')
        if self.seed < 0 or self.progress_every < 0:
            raise ValueError('seed and progress interval must be nonnegative')


def generate_history(customers: list[dict], accounts: list[dict], options: HistoryOptions):
    """Returns four frames. Input balances represent the state at start, in rubles."""
    options.validate()
    rng = np.random.default_rng(options.seed)
    customer_ids = [str(x['customer_id']) for x in customers]
    profiles = assign_profiles(customer_ids, options.seed)
    customer_set = set(customer_ids)
    ordered = sorted(accounts, key=lambda a: str(a['account_id']))
    if len({str(a['account_id']) for a in ordered}) != len(ordered):
        raise ValueError('Duplicate account_id')
    state = {}
    eligible_by_currency = defaultdict(list)
    for a in ordered:
        aid, owner = str(a['account_id']), str(a['customer_id'])
        if owner not in customer_set:
            raise ValueError('Account owner is not a customer')
        initial = minor(a['balance'])
        if initial < 0:
            raise ValueError('Negative initial customer balance')
        created = pd.Timestamp(a['account_created_at'])
        if created.tzinfo is None:
            raise ValueError('Account creation time must have timezone')
        row = dict(id=aid, owner=owner, number=str(a['number']), currency=str(a['currency']),
                   initial=initial, balance=initial, per=minor(a['per_transfer_limit']),
                   daily=minor(a['daily_limit']), status=str(a['status']), created=created)
        if row['per'] < 0 or row['daily'] < 0:
            raise ValueError('Account limits must be nonnegative')
        state[aid] = row
        if row['status'] == 'ACTIVE' and created <= options.start:
            eligible_by_currency[row['currency']].append(aid)
    eligible = [aid for currency in sorted(eligible_by_currency)
                if len(eligible_by_currency[currency]) > 1 for aid in eligible_by_currency[currency]]
    if not eligible:
        raise ValueError('Need at least two active same-currency accounts existing at period start')
    account_profiles = [profiles[UUID(state[aid]['owner'])] for aid in eligible]
    weights = activity_weights(account_profiles, rng)
    indices = rng.choice(len(eligible), size=options.count, p=weights / weights.sum())
    selected_profiles = [account_profiles[i] for i in indices]
    times = sample_times(options.start, options.end, selected_profiles, rng)
    scenario_values = draw_scenarios(options.fraud_count, rng)
    labels = [None] * (options.count - options.fraud_count) + list(scenario_values)
    rng.shuffle(labels)
    # Some rapid transfers cluster around a previously proposed operation from the same account.
    prior_time = {}
    planned = []
    for i, index in enumerate(indices):
        aid, when, scenario = eligible[index], times[i], labels[i]
        param = fraud_parameters(scenario, rng) if scenario else None
        if param and param.hour_shift:
            shifted = when + timedelta(hours=param.hour_shift)
            if options.start <= shifted < options.end:
                when = shifted
        if param and param.burst and aid in prior_time:
            when = prior_time[aid] + timedelta(seconds=int(rng.integers(10, 601)))
            if when >= options.end:
                when = prior_time[aid]
        prior_time[aid] = when
        planned.append((when, i, aid, scenario, param))
    planned.sort(key=lambda x: (x[0], x[1]))
    known = defaultdict(set)
    outgoing_day = defaultdict(int)
    hubs = {c: ids[int(rng.integers(len(ids)))] for c, ids in eligible_by_currency.items() if len(ids) > 1}
    tx_rows, label_rows, ledger_rows = [], [], []
    for seq, (when, _, source_id, scenario, param) in enumerate(planned):
        source = state[source_id]
        choices = eligible_by_currency[source['currency']]
        known_choices = sorted(known[source_id])
        use_new = bool(param and param.prefer_new_payee)
        if scenario == 'money_mule' and hubs[source['currency']] != source_id and rng.random() < 0.6:
            target_id = hubs[source['currency']]
        elif known_choices and not use_new and rng.random() < 0.72:
            target_id = known_choices[int(rng.integers(len(known_choices)))]
        else:
            # Select uniformly excluding the source without allocating a list each time.
            idx = int(rng.integers(len(choices) - 1))
            if choices[idx] == source_id:
                target_id = choices[-1]
            else:
                target_id = choices[idx]
            if use_new and target_id in known[source_id]:
                for _ in range(8):
                    candidate = choices[int(rng.integers(len(choices)))]
                    if candidate != source_id and candidate not in known[source_id]:
                        target_id = candidate
                        break
        target = state[target_id]
        amount = sample_amount_minor(profiles[UUID(source['owner'])], rng)
        if param:
            amount = max(1, int(Decimal(amount) * Decimal(str(param.amount_multiplier))))
        transfer_id = str(uuid5(NAMESPACE, f'{options.seed}:{seq}'))
        day_key = (source_id, when.date())
        if amount > source['per'] or outgoing_day[day_key] + amount > source['daily']:
            status, failure = 'REJECTED', 'LIMIT_EXCEEDED'
        elif amount > source['balance']:
            status, failure = 'FAILED', 'INSUFFICIENT_FUNDS'
        else:
            status, failure = 'COMPLETED', None
            source['balance'] -= amount
            target['balance'] += amount
            outgoing_day[day_key] += amount
            known[source_id].add(target_id)
            ledger_rows.extend((
                dict(transfer_id=transfer_id, timestamp=when, account_id=source_id, direction='DEBIT', amount_minor=amount, balance_after_minor=source['balance']),
                dict(transfer_id=transfer_id, timestamp=when, account_id=target_id, direction='CREDIT', amount_minor=amount, balance_after_minor=target['balance']),
            ))
        tx_rows.append(dict(transfer_id=transfer_id, timestamp=when, from_account_id=source_id,
                            to_account_id=target_id, from_account=source['number'], to_account=target['number'],
                            amount_minor=amount, currency=source['currency'], status=status, failure_reason=failure))
        label_rows.append(dict(transfer_id=transfer_id, is_fraud=scenario is not None, scenario=scenario))
        if options.progress_every and ((seq + 1) % options.progress_every == 0 or seq + 1 == options.count):
            print(f'Generated {seq + 1}/{options.count} ({100 * (seq + 1) // options.count}%)', file=sys.stderr)
    balances = [dict(account_id=a['id'], account_number=a['number'], currency=a['currency'],
                     initial_balance_minor=a['initial'], final_balance_minor=a['balance'],
                     per_transfer_limit_minor=a['per'], daily_limit_minor=a['daily'],
                     account_status=a['status'], account_created_at=a['created']) for a in state.values()]
    transactions = pd.DataFrame(tx_rows)
    ledger = pd.DataFrame(ledger_rows, columns=['transfer_id', 'timestamp', 'account_id', 'direction', 'amount_minor', 'balance_after_minor'])
    transactions['timestamp'] = pd.to_datetime(transactions['timestamp'], utc=True)
    ledger['timestamp'] = pd.to_datetime(ledger['timestamp'], utc=True)
    for col in ('amount_minor', 'balance_after_minor'):
        ledger[col] = ledger[col].astype('int64')
    return transactions, pd.DataFrame(label_rows), ledger, pd.DataFrame(balances)


def save_history(frames, output: Path, options: HistoryOptions):
    output.mkdir(parents=True, exist_ok=True)
    names = ['transactions.parquet', 'fraud_labels.parquet', 'ledger_entries.parquet', 'final_balances.parquet', 'generation_metadata.json']
    if any((output / name).exists() for name in names):
        raise FileExistsError('Output already exists; choose an empty output directory')
    tx, labels, ledger, balances = frames
    metrics = validate_history(*frames, expected_count=options.count, expected_fraud_count=options.fraud_count,
                               start=options.start, end=options.end)
    for frame, name in zip(frames, names[:4], strict=True):
        frame.to_parquet(output / name, index=False)
    metadata = dict(seed=options.seed, count=options.count, fraud_count=options.fraud_count,
                    start=options.start.isoformat(), end=options.end.isoformat(), metrics=metrics,
                    content_sha256=deterministic_digest(*frames))
    (output / names[-1]).write_text(json.dumps(metadata, indent=2, ensure_ascii=False, default=str) + '\n')
    return metadata


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline synthetic transaction history (database is read-only)')
    parser.add_argument('--count', type=int, default=500_000)
    parser.add_argument('--fraud-count', type=int, default=None)
    parser.add_argument('--fraud-rate', type=float, default=0.01)
    parser.add_argument('--seed', type=int, default=42)
    parser.add_argument('--start', type=parse_utc, default=DEFAULT_START)
    parser.add_argument('--end', type=parse_utc, default=DEFAULT_END)
    parser.add_argument('--output-dir', type=Path, default=Path('data'))
    parser.add_argument('--progress-every', type=int, default=10_000)
    args = parser.parse_args(argv)
    if not 0 <= args.fraud_rate <= 1:
        parser.error('fraud-rate must be between 0 and 1')
    fraud_count = args.fraud_count if args.fraud_count is not None else int((Decimal(args.count) * Decimal(str(args.fraud_rate))).to_integral_value())
    options = HistoryOptions(args.count, fraud_count, args.start, args.end, args.seed, args.progress_every)
    options.validate()
    names = ('transactions.parquet', 'fraud_labels.parquet', 'ledger_entries.parquet', 'final_balances.parquet', 'generation_metadata.json')
    if any((args.output_dir / name).exists() for name in names):
        parser.error('Output files already exist; choose an empty output directory')
    from config import Settings
    from src.database import read_history_snapshot
    customers, accounts = read_history_snapshot(Settings.load(), options.start)
    frames = generate_history(customers, accounts, options)
    metadata = save_history(frames, args.output_dir, options)
    print(json.dumps(metadata, ensure_ascii=False, default=str))


if __name__ == '__main__':
    main()
