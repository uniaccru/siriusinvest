"""Offline V2: customer attempts and synthetic external incomes in event order."""
from __future__ import annotations

import argparse
from collections import defaultdict
from dataclasses import dataclass, asdict
from datetime import timedelta
from decimal import Decimal
from pathlib import Path
import json
import sys
import time
import resource
from uuid import UUID

import numpy as np
import pandas as pd

from generators.history_generator import HistoryOptions, DEFAULT_START, DEFAULT_END, minor, parse_utc
from generators.normal_generator import activity_weights, sample_amount_minor, sample_times
from generators.fraud_generator import draw_scenarios, fraud_parameters
from generators.profiles import assign_profiles
from generators.income_generator import IncomeConfig, generate_income_events


@dataclass(frozen=True)
class V2Result:
    transactions: pd.DataFrame
    labels: pd.DataFrame
    ledger: pd.DataFrame
    balances: pd.DataFrame
    incomes: pd.DataFrame


def _uuid(rng):
    """Independent pseudorandom UUID; not derived from event order or label."""
    return str(UUID(bytes=rng.bytes(16), version=4))


def generate_history_v2(customers, accounts, system, options: HistoryOptions, income_config=None):
    """Simulate exclusively in memory; monetary state uses integer kopecks."""
    options.validate()
    # Separate streams for identities, labels, schedule and income ensure the ID
    # generator does not encode class or event position.
    schedule_seed, fraud_seed, id_seed, payment_seed, income_seed = np.random.SeedSequence(options.seed).spawn(5)
    schedule_rng = np.random.default_rng(schedule_seed)
    fraud_rng = np.random.default_rng(fraud_seed)
    id_rng = np.random.default_rng(id_seed)
    payment_rng = np.random.default_rng(payment_seed)
    income_rng = np.random.default_rng(income_seed)
    ids = [str(c['customer_id']) for c in customers]
    profiles = assign_profiles(ids, options.seed)
    state, by_currency = {}, defaultdict(list)
    for a in sorted(accounts, key=lambda a: str(a['account_id'])):
        aid, owner = str(a['account_id']), str(a['customer_id'])
        if aid in state or UUID(owner) not in profiles:
            raise ValueError('Duplicate account or unknown customer')
        created = pd.Timestamp(a['account_created_at'])
        if created.tzinfo is None:
            raise ValueError('Account dates must be timezone aware')
        row = dict(id=aid, owner=owner, number=str(a['number']), currency=str(a['currency']),
                   initial=minor(a['balance']), balance=minor(a['balance']), per=minor(a['per_transfer_limit']),
                   daily=minor(a['daily_limit']), status=str(a['status']), created=created, kind='CUSTOMER')
        if min(row['initial'], row['per'], row['daily']) < 0:
            raise ValueError('Negative customer balance or limit')
        state[aid] = row
        if row['status'] == 'ACTIVE' and created <= options.start:
            by_currency[row['currency']].append(aid)
    system_id = str(system['account_id'])
    system_created = pd.Timestamp(system['account_created_at'])
    if system_id in state or system_created.tzinfo is None or system_created > options.start:
        raise ValueError('Invalid system account or creation timestamp')
    sysrow = dict(id=system_id, owner=None, number=str(system['number']), currency=str(system['currency']),
                  initial=minor(system['balance']), balance=minor(system['balance']),
                  per=minor(system['per_transfer_limit']), daily=minor(system['daily_limit']),
                  status=str(system['status']), created=system_created, kind='SYSTEM')
    if sysrow['status'] != 'ACTIVE':
        raise ValueError('System account is not active')
    state[system_id] = sysrow
    if sysrow['currency'] != 'RUB' or any(a['currency'] != sysrow['currency'] for a in state.values()):
        raise ValueError('V2 requires all accounts in system currency RUB')
    if sum(a['initial'] for a in state.values()) != 0:
        raise ValueError('Initial system and customer balances must sum to zero')
    eligible = [aid for curr in sorted(by_currency) if len(by_currency[curr]) > 1 for aid in by_currency[curr]]
    if not eligible:
        raise ValueError('At least two same-currency active customer accounts required')
    available_accounts = [a for a in accounts if str(a['account_id']) in state and
                          state[str(a['account_id'])]['status'] == 'ACTIVE' and
                          state[str(a['account_id'])]['created'] <= options.start and
                          state[str(a['account_id'])]['currency'] == sysrow['currency']]
    incomes = generate_income_events(customers, available_accounts, profiles, options.start, options.end,
                                     income_rng, income_config or IncomeConfig())
    account_profiles = [profiles[UUID(state[a]['owner'])] for a in eligible]
    weights = activity_weights(account_profiles, schedule_rng)
    selected = schedule_rng.choice(len(eligible), size=options.count, p=weights / weights.sum())
    times = sample_times(options.start, options.end, [account_profiles[i] for i in selected], schedule_rng)
    labels = [None] * (options.count - options.fraud_count) + list(draw_scenarios(options.fraud_count, fraud_rng))
    fraud_rng.shuffle(labels)
    # Typical behaviour also includes genuine clusters. Fraud burst preference is
    # a weak stochastic increment, not a deterministic fraud marker.
    last_time = {}
    plans = []
    for idx, source_idx in enumerate(selected):
        source_id = eligible[source_idx]
        when = times[idx]
        scenario = labels[idx]
        param = fraud_parameters(scenario, fraud_rng) if scenario else None
        if param and param.hour_shift:
            shifted = when + timedelta(hours=param.hour_shift)
            if options.start <= shifted < options.end:
                when = shifted
        burst = schedule_rng.random() < 0.13
        if param and param.burst and fraud_rng.random() < 0.18:
            burst = True
        if burst and source_id in last_time:
            candidate = last_time[source_id] + timedelta(seconds=int(schedule_rng.integers(10, 601)))
            if candidate < options.end:
                when = candidate
        last_time[source_id] = when
        plans.append((when, 1, idx, source_id, scenario, param))
    for idx, item in enumerate(incomes):
        if item['to_account_id'] not in state or item['currency'] != sysrow['currency']:
            raise ValueError('Income destination/currency mismatch')
        if not options.start <= item['timestamp'] < options.end or item['amount_minor'] <= 0:
            raise ValueError('Invalid income event')
        plans.append((item['timestamp'], 0, idx, None, None, None))
    plans.sort(key=lambda x: (x[0], x[1], x[2]))
    known, spent = defaultdict(set), defaultdict(int)
    rotating_receivers = {}
    tx_rows, label_rows, ledger_rows, income_rows = [], [], [], []
    generated_ids = set()
    customer_done = 0
    for seq, (when, kind, idx, source_id, scenario, param) in enumerate(plans):
        transfer_id = _uuid(id_rng)
        if transfer_id in generated_ids:
            raise RuntimeError('Random identifier collision')
        generated_ids.add(transfer_id)
        if kind == 0:
            income = incomes[idx]
            source, target = sysrow, state[income['to_account_id']]
            amount = int(income['amount_minor'])
            status, failure = 'COMPLETED', None
        else:
            source = state[source_id]
            choices = by_currency[source['currency']]
            prior = sorted(known[source_id])
            prefer_new = bool(param and param.prefer_new_payee)
            # A small monthly rotating receiver pool models intermediaries and
            # ordinary popular recipients. Neither a UUID nor the pool implies fraud.
            pool_key = (source['currency'], when.year, when.month)
            if pool_key not in rotating_receivers:
                pool_size = max(1, len(choices) // 20)
                pool_indices = payment_rng.choice(len(choices), size=pool_size, replace=False)
                rotating_receivers[pool_key] = [choices[int(j)] for j in pool_indices]
            pool = rotating_receivers[pool_key]
            pool_probability = 0.20 if scenario == 'money_mule' else 0.02
            candidate = pool[int(payment_rng.integers(len(pool)))] if payment_rng.random() < pool_probability else None
            if candidate is not None and candidate != source_id:
                dest = candidate
            elif prior and not prefer_new and payment_rng.random() < 0.72:
                dest = prior[int(payment_rng.integers(len(prior)))]
            else:
                dest = choices[int(payment_rng.integers(len(choices) - 1))]
                if dest == source_id:
                    dest = choices[-1]
                if prefer_new and dest in known[source_id]:
                    for _ in range(8):
                        candidate = choices[int(payment_rng.integers(len(choices)))]
                        if candidate != source_id and candidate not in known[source_id]:
                            dest = candidate
                            break
            target = state[dest]
            amount = sample_amount_minor(profiles[UUID(source['owner'])], payment_rng)
            if param:
                amount = max(1, int(Decimal(amount) * Decimal(str(param.amount_multiplier))))
            day_key = (source_id, when.date())
            if amount > source['per']:
                status, failure = 'FAILED', 'PER_TRANSFER_LIMIT_EXCEEDED'
            elif spent[day_key] + amount > source['daily']:
                status, failure = 'FAILED', 'DAILY_LIMIT_EXCEEDED'
            elif amount > source['balance']:
                status, failure = 'FAILED', 'INSUFFICIENT_FUNDS'
            else:
                status, failure = 'COMPLETED', None
                spent[day_key] += amount
                known[source_id].add(dest)
        if status == 'COMPLETED':
            source['balance'] -= amount
            target['balance'] += amount
            for account, direction in ((source, 'DEBIT'), (target, 'CREDIT')):
                ledger_rows.append(dict(transfer_id=transfer_id, event_sequence=seq, timestamp=when,
                                        account_id=account['id'], direction=direction, amount_minor=amount,
                                        balance_after_minor=account['balance']))
        row = dict(transfer_id=transfer_id, event_sequence=seq, timestamp=when,
                   from_account_id=source['id'], to_account_id=target['id'], from_account=source['number'],
                   to_account=target['number'], amount_minor=amount, currency=source['currency'], status=status)
        if kind == 0:
            row['income_type'] = income['income_type']
            income_rows.append(row)
        else:
            row['failure_reason'] = failure
            tx_rows.append(row)
            label_rows.append(dict(transfer_id=transfer_id, is_fraud=scenario is not None, scenario=scenario))
            customer_done += 1
            if options.progress_every and (customer_done % options.progress_every == 0 or customer_done == options.count):
                print(f'Customer events {customer_done}/{options.count}', file=sys.stderr)
    balance_rows = [dict(account_id=a['id'], customer_id=a['owner'], account_type=a['kind'], account_number=a['number'],
                         currency=a['currency'], initial_balance_minor=a['initial'], final_balance_minor=a['balance'],
                         per_transfer_limit_minor=a['per'], daily_limit_minor=a['daily'], account_status=a['status'],
                         account_created_at=a['created']) for a in state.values()]
    tx = pd.DataFrame(tx_rows)
    ledger = pd.DataFrame(ledger_rows, columns=['transfer_id', 'event_sequence', 'timestamp', 'account_id', 'direction', 'amount_minor', 'balance_after_minor'])
    inc = pd.DataFrame(income_rows, columns=['transfer_id', 'event_sequence', 'timestamp', 'from_account_id', 'to_account_id', 'from_account', 'to_account', 'amount_minor', 'currency', 'status', 'income_type'])
    for frame in (tx, ledger, inc):
        frame['timestamp'] = pd.to_datetime(frame['timestamp'], utc=True)
    for col in ('amount_minor', 'balance_after_minor', 'event_sequence'):
        ledger[col] = ledger[col].astype('int64')
    for col in ('amount_minor', 'event_sequence'):
        inc[col] = inc[col].astype('int64')
    return V2Result(tx, pd.DataFrame(label_rows), ledger, pd.DataFrame(balance_rows), inc)


def save_history_v2(result, output, options, income_config=None, elapsed_seconds=None):
    from generators.validation_v2 import validate_history_v2, deterministic_digest_v2
    output = Path(output)
    names = ('transactions.parquet', 'fraud_labels.parquet', 'ledger_entries.parquet', 'final_balances.parquet', 'income_transfers.parquet', 'generation_metadata.json')
    if output.exists() and any((output / name).exists() for name in names):
        raise FileExistsError('Output exists; choose a fresh directory')
    frames = (result.transactions, result.labels, result.ledger, result.balances, result.incomes)
    metrics = validate_history_v2(*frames, expected_count=options.count, expected_fraud_count=options.fraud_count,
                                  start=options.start, end=options.end)
    output.mkdir(parents=True, exist_ok=True)
    for frame, name in zip(frames, names[:5], strict=True):
        frame.to_parquet(output / name, index=False)
    metadata = dict(version=2, seed=options.seed, count=options.count, fraud_count=options.fraud_count,
                    start=options.start.isoformat(), end=options.end.isoformat(), metrics=metrics,
                    income_config=asdict(income_config or IncomeConfig()),
                    content_sha256=deterministic_digest_v2(*frames), generation_seconds=elapsed_seconds,
                    peak_rss_bytes=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss)
    (output / names[-1]).write_text(json.dumps(metadata, indent=2, ensure_ascii=False, default=str) + '\n')
    return metadata


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline V2 transaction and income generation')
    parser.add_argument('--count', type=int, default=500_000)
    parser.add_argument('--fraud-count', type=int, default=5_000)
    parser.add_argument('--seed', type=int, default=42)
    parser.add_argument('--start', type=parse_utc, default=DEFAULT_START)
    parser.add_argument('--end', type=parse_utc, default=DEFAULT_END)
    parser.add_argument('--output-dir', type=Path, default=Path('data/full_500k_v2'))
    parser.add_argument('--progress-every', type=int, default=10_000)
    parser.add_argument('--income-ranges-json', help='JSON object with profile ranges in integer kopecks')
    parser.add_argument('--income-enrolled-probability', type=float, default=0.95)
    parser.add_argument('--income-monthly-probability', type=float, default=0.96)
    parser.add_argument('--income-day-jitter', type=int, default=2)
    parser.add_argument('--income-variation-bps', type=int, default=1000)
    args = parser.parse_args(argv)
    options = HistoryOptions(args.count, args.fraud_count, args.start, args.end, args.seed, args.progress_every)
    options.validate()
    if args.output_dir.exists() and any(args.output_dir.iterdir()):
        parser.error('Output directory must be empty')
    if args.income_ranges_json:
        try:
            ranges = json.loads(args.income_ranges_json)
            income_cfg = IncomeConfig(monthly_ranges_minor=ranges,
                enrolled_probability=args.income_enrolled_probability,
                monthly_payment_probability=args.income_monthly_probability,
                max_day_jitter=args.income_day_jitter, max_variation_bps=args.income_variation_bps)
        except (json.JSONDecodeError, TypeError) as exc:
            parser.error(f'Invalid income configuration: {exc}')
    else:
        income_cfg = IncomeConfig(enrolled_probability=args.income_enrolled_probability,
            monthly_payment_probability=args.income_monthly_probability,
            max_day_jitter=args.income_day_jitter, max_variation_bps=args.income_variation_bps)
    income_cfg.validate()
    from src.snapshot_v2 import read_history_snapshot_v2
    customers, accounts, system = read_history_snapshot_v2(options.start)
    started = time.perf_counter()
    result = generate_history_v2(customers, accounts, system, options, income_cfg)
    metadata = save_history_v2(result, args.output_dir, options, income_cfg, elapsed_seconds=time.perf_counter() - started)
    print(json.dumps(metadata, ensure_ascii=False, default=str))


if __name__ == '__main__':
    main()
