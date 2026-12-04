"""Transactional V2 research import, using local psql without reading secrets.

Only bank_history_synthetic is a production target. Test mode is restricted to
throwaway test_bank_history_*_synthetic databases; no mode allows source DBs.
A successful, read-only dry-run receipt is mandatory for each import.
"""
from __future__ import annotations

import argparse
import csv
from datetime import datetime
from decimal import Decimal
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

import pandas as pd
from generators.validation_v2 import validate_history_v2, deterministic_digest_v2

TARGET = 'bank_history_synthetic'
TEST_TARGET = re.compile(r'^test_bank_history_[a-z0-9_]+_synthetic$')

# Definitions are included, not just names, so replacement or disabling of a
# constraint/trigger between dry-run and lock acquisition is detected.
SCHEMA_FINGERPRINT = """(SELECT encode(sha256(convert_to(coalesce(string_agg(item, E'\\n' ORDER BY item),''),'UTF8')),'hex') FROM (
 SELECT 'c:'||c.conname||':'||c.convalidated::text||':'||pg_get_constraintdef(c.oid) AS item
 FROM pg_constraint c WHERE c.connamespace='public'::regnamespace
 UNION ALL
 SELECT 't:'||t.tgname||':'||t.tgenabled::text||':'||pg_get_triggerdef(t.oid) AS item
 FROM pg_trigger t JOIN pg_class r ON r.oid=t.tgrelid JOIN pg_namespace n ON n.oid=r.relnamespace
 WHERE NOT t.tgisinternal AND n.nspname='public'
 UNION ALL
 SELECT 'i:'||indexname||':'||indexdef AS item FROM pg_indexes WHERE schemaname='public'
 ) definitions)"""

FILES = ('transactions.parquet', 'fraud_labels.parquet', 'ledger_entries.parquet',
         'final_balances.parquet', 'income_transfers.parquet', 'generation_metadata.json')


def check_target(name, test_mode=False):
    if name != TARGET and not (test_mode and TEST_TARGET.fullmatch(name)):
        raise ValueError('Database is not an allowed isolated import target')
    if test_mode and name == TARGET:
        raise ValueError('Test mode cannot target the production import database')


def sha_file(path):
    digest = sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b''):
            digest.update(chunk)
    return digest.hexdigest()


def hashes(directory):
    return {name: sha_file(directory / name) for name in FILES}


def java_request_hash(from_number, to_number, amount_minor, currency):
    amount_minor = int(amount_minor)
    if amount_minor <= 0:
        raise ValueError('Amount must be positive')
    amount = f'{amount_minor // 100}.{amount_minor % 100:02d}'
    return sha256(f'{from_number}|{to_number}|{amount}|{currency}'.encode('utf-8')).hexdigest()


def container_id():
    proc = subprocess.run(['docker', 'ps', '-q', '--filter', 'label=com.docker.compose.project=siriusinvest',
                           '--filter', 'label=com.docker.compose.service=db'], capture_output=True, text=True, check=True)
    ids = proc.stdout.split()
    if len(ids) != 1:
        raise RuntimeError('Expected exactly one running SiriusInvest PostgreSQL container')
    return ids[0]


def psql_cmd(cid, database, readonly=False):
    cmd = ['docker', 'exec', '-i']
    if readonly:
        cmd += ['-e', 'PGOPTIONS=-c default_transaction_read_only=on']
    return cmd + [cid, 'psql', '-X', '-q', '-A', '-t', '-U', 'postgres', '-d', database, '-v', 'ON_ERROR_STOP=1']


def read_database_snapshot(cid, database, start):
    """One read-only snapshot; never reads sensitive user fields."""
    sql = '''BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT json_build_object(
 'database', current_database(), 'read_only', current_setting('transaction_read_only'),
 'user_count', (select count(*) from users), 'account_count', (select count(*) from accounts),
 'transfer_count', (select count(*) from transfers), 'ledger_count', (select count(*) from ledger_entries),
 'customer_count', (select count(*) from users where role='CUSTOMER'),
 'system_count', (select count(*) from users where role='SYSTEM'),
 'later_entries', exists(select 1 from ledger_entries where created_at >= :'start'::timestamptz),
 'has_ml', exists(select 1 from pg_namespace where nspname='ml'),
 'transfer_fingerprint', (select encode(sha256(convert_to(coalesce(string_agg(row_to_json(t)::text,';' order by t.id),''),'UTF8')),'hex') from transfers t),
 'ledger_fingerprint', (select encode(sha256(convert_to(coalesce(string_agg(row_to_json(l)::text,';' order by l.id),''),'UTF8')),'hex') from ledger_entries l),
 'accounts', (select coalesce(json_agg(json_build_object('id',a.id,'owner',a.owner_id,'owner_role',u.role,
  'number',a.number,'type',a.type,'currency',a.currency,'balance',a.balance::text,'status',a.status,
  'per_transfer_limit',a.per_transfer_limit::text,'daily_limit',a.daily_limit::text,'created_at',a.created_at)
  order by a.id),'[]'::json) from accounts a join users u on u.id=a.owner_id)
)::text;
ROLLBACK;'''
    shape = """(SELECT encode(sha256(convert_to(coalesce(string_agg(item,E'\\n' ORDER BY item),''),'UTF8')),'hex') FROM (
SELECT 'c:'||c.conname||':'||c.contype::text||':'||c.convalidated::text AS item FROM pg_constraint c WHERE c.connamespace='public'::regnamespace
UNION ALL SELECT 't:'||t.tgname||':'||t.tgenabled::text FROM pg_trigger t JOIN pg_class r ON r.oid=t.tgrelid JOIN pg_namespace n ON n.oid=r.relnamespace WHERE NOT t.tgisinternal AND n.nspname='public'
UNION ALL SELECT 'i:'||indexname FROM pg_indexes WHERE schemaname='public') definitions)"""
    sql = sql.replace(" 'accounts', (select", " 'schema_fingerprint', " + SCHEMA_FINGERPRINT + ", 'schema_shape', " + shape + ", 'accounts', (select")
    command = psql_cmd(cid, database, True) + ['-v', 'start=' + start]
    proc = subprocess.run(command, input=sql, capture_output=True, text=True, check=True)
    result = json.loads(proc.stdout)
    if result['database'] != database or result['read_only'] != 'on':
        raise RuntimeError('Unexpected database or non-read-only snapshot')
    return result


def _minor(value):
    n = Decimal(str(value)) * 100
    if n != n.to_integral_value():
        raise ValueError('Invalid monetary precision')
    return int(n)


def verify_snapshot(snapshot, balances, start, test_mode=False):
    if snapshot['has_ml'] or snapshot['later_entries']:
        raise ValueError('Destination is already imported or contains later entries')
    if snapshot['account_count'] != len(balances) or snapshot['user_count'] != snapshot['customer_count'] + 1 or snapshot['system_count'] != 1:
        raise ValueError('Unexpected target users or account counts')
    if not test_mode and (snapshot['user_count'], snapshot['account_count'], snapshot['transfer_count'], snapshot['ledger_count'], snapshot['customer_count']) != (5001, 7501, 7500, 15000, 5000):
        raise ValueError('Target is not the expected initial bank snapshot')
    actual = {x['id']: x for x in snapshot['accounts']}
    expected = balances.set_index('account_id')
    if set(actual) != set(expected.index):
        raise ValueError('Target account IDs differ from dataset')
    for key, a in actual.items():
        b = expected.loc[key]
        if (a['number'] != b.account_number or a['type'] != b.account_type or a['owner_role'] != b.account_type
            or a['currency'] != b.currency or a['status'] != b.account_status
            or _minor(a['balance']) != b.initial_balance_minor
            or _minor(a['per_transfer_limit']) != b.per_transfer_limit_minor
            or _minor(a['daily_limit']) != b.daily_limit_minor
            or pd.Timestamp(a['created_at']) != pd.Timestamp(b.account_created_at)
            or (a['type'] == 'CUSTOMER' and a['owner'] != b.customer_id)):
            raise ValueError('Target account snapshot does not match dataset')
    return sha256(json.dumps(snapshot, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def load_dataset(directory, test_mode=False):
    directory = Path(directory)
    before = hashes(directory)
    metadata = json.loads((directory / 'generation_metadata.json').read_text())
    if metadata.get('version') != 2 or not isinstance(metadata.get('seed'), int):
        raise ValueError('Expected V2 dataset with integer seed')
    frames = tuple(pd.read_parquet(directory / n) for n in FILES[:5])
    tx, labels, ledger, balances, incomes = frames
    # psql treats a standalone \\. line as end-of-COPY even inside CSV input.
    # Reject control characters in every text cell before opening a database session.
    for frame in frames:
        for column in frame.columns:
            if pd.api.types.is_string_dtype(frame[column].dtype) or frame[column].dtype == object:
                for value in frame[column]:
                    if isinstance(value, str):
                        _safe_text(value)
    allowed_scenarios = {'account_takeover', 'rapid_transfers', 'unusual_amount', 'new_payee_fraud', 'money_mule'}
    if not labels.scenario.dropna().isin(allowed_scenarios).all():
        raise ValueError('Unknown fraud scenario')
    if not incomes.income_type.isin(['salary', 'pension', 'external']).all():
        raise ValueError('Unknown income type')
    if not tx.failure_reason.dropna().isin(['INSUFFICIENT_FUNDS', 'PER_TRANSFER_LIMIT_EXCEEDED', 'DAILY_LIMIT_EXCEEDED']).all():
        raise ValueError('Unknown failure reason')
    validate_history_v2(*frames, expected_count=metadata['count'], expected_fraud_count=metadata['fraud_count'],
                        start=metadata['start'], end=metadata['end'])
    digest = deterministic_digest_v2(*frames)
    if digest != metadata['content_sha256']:
        raise ValueError('Dataset content digest mismatch')
    if hashes(directory) != before:
        raise ValueError('Dataset files changed during validation')
    if not test_mode:
        expected_scenarios = {'account_takeover': 1500, 'rapid_transfers': 1000, 'unusual_amount': 1000,
                              'new_payee_fraud': 750, 'money_mule': 750}
        if ((len(tx), int(labels.is_fraud.sum()), len(incomes), len(ledger), len(balances)) != (500000, 5000, 13777, 970376, 7501)
                or metadata['seed'] != 42
                or pd.Timestamp(metadata['start']) != pd.Timestamp('2026-09-01T00:00:00Z')
                or pd.Timestamp(metadata['end']) != pd.Timestamp('2026-11-30T00:00:00Z')
                or tx.status.value_counts().to_dict() != {'COMPLETED': 471411, 'FAILED': 28589}
                or labels.scenario.value_counts().to_dict() != expected_scenarios
                or int(balances.loc[balances.account_type.eq('CUSTOMER'), 'initial_balance_minor'].sum()) != 41036686600
                or int(balances.loc[balances.account_type.eq('CUSTOMER'), 'final_balance_minor'].sum()) != 158959003001):
            raise ValueError('Dataset differs from the authorized full V2 import')
    number_map = balances.set_index('account_id').account_number
    for frame in (tx, incomes):
        if not (frame.from_account_id.map(number_map).eq(frame.from_account) & frame.to_account_id.map(number_map).eq(frame.to_account)).all():
            raise ValueError('Transfer account numbers differ from account snapshot')
    return before, metadata, frames


def _safe_text(value):
    if any(ch in value for ch in ('\r', '\n', '\\', '\x00')):
        raise ValueError('Unsafe COPY text')
    return value


def _csv_rows(stream, frame, cols):
    writer = csv.writer(stream, lineterminator='\n')
    for row in frame[cols].itertuples(index=False, name=None):
        values = ['' if pd.isna(value) else value.isoformat() if hasattr(value, 'isoformat') else value for value in row]
        writer.writerow([_safe_text(value) if isinstance(value, str) else value for value in values])
    stream.write('\\.\n')
    stream.flush()


def _write(stream, sql):
    stream.write(sql + '\n')
    stream.flush()


def _sql_literal(value):
    """Quote an internally generated SQL string literal."""
    return "'" + str(value).replace("'", "''") + "'"


def _do_assert(condition, message):
    return f"IF NOT ({condition}) THEN RAISE EXCEPTION '{message}'; END IF;"


def _copy(stream, table, frame, cols):
    print(f'COPY {table}: {len(frame)} rows', file=sys.stderr, flush=True)
    _write(stream, f"COPY {table} ({','.join(cols)}) FROM STDIN WITH (FORMAT CSV);")
    _csv_rows(stream, frame, cols)


def run_import(dataset, database, mode, receipt, test_mode=False, failpoint=False):
    """Dry-run validates with SELECT only; apply requires receipt and commits once."""
    check_target(database, test_mode)
    if mode not in ('dry-run', 'apply'):
        raise ValueError('mode must be dry-run or apply')
    if failpoint and not test_mode:
        raise ValueError('Failure injection is restricted to tests')
    dataset, receipt = Path(dataset), Path(receipt)
    file_hashes, metadata, frames = load_dataset(dataset, test_mode)
    tx, labels, ledger, balances, incomes = frames
    cid = container_id()
    snap = read_database_snapshot(cid, database, metadata['start'])
    if not test_mode:
        source = read_database_snapshot(cid, 'bank_ml_synthetic', metadata['start'])
        if {k: v for k, v in source.items() if k not in ('database', 'schema_fingerprint')} != {k: v for k, v in snap.items() if k not in ('database', 'schema_fingerprint')}:
            raise ValueError('Target differs from bank_ml_synthetic source snapshot')
    snapshot_hash = verify_snapshot(snap, balances, metadata['start'], test_mode)
    expected_receipt = dict(database=database, file_hashes=file_hashes,
                            content_sha256=metadata['content_sha256'], snapshot_sha256=snapshot_hash)
    if mode == 'dry-run':
        # A receipt is a local audit artifact; no PostgreSQL writes are performed.
        fd = os.open(receipt, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, 'w') as out:
            out.write(json.dumps(expected_receipt, sort_keys=True, indent=2) + '\n')
        print('Dry-run passed; database was not changed', file=sys.stderr, flush=True)
        return expected_receipt
    try:
        actual_receipt = json.loads(receipt.read_text())
    except (OSError, ValueError) as exc:
        raise ValueError('Valid dry-run receipt required') from exc
    if actual_receipt != expected_receipt:
        raise ValueError('Dataset or target changed since dry-run')
    _apply(cid, database, frames, metadata, snap, expected_receipt, test_mode, failpoint)
    return dict(status='committed', count=len(tx), income_count=len(incomes), ledger_count=len(ledger))


def _apply(cid, database, frames, metadata, snapshot, verified_receipt, test_mode, failpoint):
    tx, labels, ledger, balances, incomes = frames
    # Metadata was generated by our validated dataset. Quote all values regardless.
    start = _sql_literal(pd.Timestamp(metadata['start']).isoformat())
    tf = _sql_literal(snapshot['transfer_fingerprint'])
    lf = _sql_literal(snapshot['ledger_fingerprint'])
    baseline_users, baseline_accounts = snapshot['user_count'], snapshot['account_count']
    baseline_transfers, baseline_ledger = snapshot['transfer_count'], snapshot['ledger_count']
    event_cols = ['transfer_id','event_sequence','timestamp','from_account_id','to_account_id',
                  'from_account','to_account','amount_minor','currency','status']
    tx_cols = event_cols + ['failure_reason']
    income_cols = event_cols + ['income_type']
    ledger_cols = ['transfer_id','event_sequence','timestamp','account_id','direction','amount_minor','balance_after_minor']
    balance_cols = ['account_id','customer_id','account_type','account_number','currency','initial_balance_minor',
                    'final_balance_minor','per_transfer_limit_minor','daily_limit_minor','account_status','account_created_at']
    label_cols = ['transfer_id','is_fraud','scenario']
    event_ddl = '''transfer_id uuid PRIMARY KEY,event_sequence bigint NOT NULL, timestamp timestamptz NOT NULL,
        from_account_id uuid NOT NULL,to_account_id uuid NOT NULL,from_account text NOT NULL,to_account text NOT NULL,
        amount_minor bigint NOT NULL,currency text NOT NULL,status text NOT NULL'''
    commit_sent = False
    with tempfile.TemporaryFile(mode='w+t') as log:
        proc = subprocess.Popen(psql_cmd(cid, database), stdin=subprocess.PIPE, stdout=log, stderr=log, text=True)
        try:
            stream = proc.stdin
            _write(stream, 'BEGIN;')
            _write(stream, "SET LOCAL lock_timeout = '10s';")
            _write(stream, 'SELECT pg_advisory_xact_lock(7270003);')
            _write(stream, 'LOCK TABLE users, accounts, transfers, ledger_entries, audit_log, outbox_event, request_nonce IN ACCESS EXCLUSIVE MODE;')
            _write(stream, "DO $lock$ BEGIN IF to_regclass('public.databasechangelog') IS NOT NULL THEN LOCK TABLE public.databasechangelog IN ACCESS EXCLUSIVE MODE; END IF; IF to_regclass('public.databasechangeloglock') IS NOT NULL THEN LOCK TABLE public.databasechangeloglock IN ACCESS EXCLUSIVE MODE; END IF; END $lock$;")
            checks = ''.join([
                _do_assert(f'current_database() = {_sql_literal(database)}', 'database mismatch'),
                _do_assert("to_regnamespace('ml') IS NULL", 'target already contains ml schema'),
                _do_assert(f'(SELECT count(*) FROM users) = {baseline_users}', 'users changed'),
                _do_assert(f'(SELECT count(*) FROM accounts) = {baseline_accounts}', 'accounts changed'),
                _do_assert(f'(SELECT count(*) FROM transfers) = {baseline_transfers}', 'transfers changed'),
                _do_assert(f'(SELECT count(*) FROM ledger_entries) = {baseline_ledger}', 'ledger changed'),
                _do_assert(f"(SELECT encode(sha256(convert_to(coalesce(string_agg(row_to_json(t)::text,';' order by t.id),''),'UTF8')),'hex') FROM transfers t) = {tf}", 'transfer snapshot changed'),
                _do_assert(f"(SELECT encode(sha256(convert_to(coalesce(string_agg(row_to_json(l)::text,';' order by l.id),''),'UTF8')),'hex') FROM ledger_entries l) = {lf}", 'ledger snapshot changed'),
                _do_assert(f'NOT EXISTS (SELECT 1 FROM ledger_entries WHERE created_at >= {start}::timestamptz)', 'ledger newer than start'),
                _do_assert(f'{SCHEMA_FINGERPRINT} = {_sql_literal(snapshot["schema_fingerprint"])}', 'schema or indexes changed'),
                _do_assert("(SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal AND tgenabled='O' AND tgname IN ('trg_ledger_append_only','trg_ledger_no_truncate','trg_audit_append_only','trg_audit_no_truncate')) = 4", 'required append-only triggers disabled'),
                _do_assert("(SELECT count(*) FROM pg_constraint WHERE contype='f' AND convalidated AND conname IN ('accounts_owner_id_fkey','ledger_entries_account_id_fkey','ledger_entries_transfer_id_fkey','transfers_from_account_id_fkey','transfers_initiator_id_fkey','transfers_to_account_id_fkey')) = 6", 'required foreign keys missing'),
            ])
            _write(stream, f'DO $guard$ BEGIN {checks} END $guard$;')
            _write(stream, f'''CREATE TEMP TABLE stage_tx ({event_ddl},failure_reason text) ON COMMIT DROP;
CREATE TEMP TABLE stage_income ({event_ddl},income_type text) ON COMMIT DROP;
CREATE TEMP TABLE stage_ledger (transfer_id uuid,event_sequence bigint,timestamp timestamptz,account_id uuid,direction text,amount_minor bigint,balance_after_minor bigint) ON COMMIT DROP;
CREATE TEMP TABLE stage_balance (account_id uuid PRIMARY KEY,customer_id uuid,account_type text,account_number text,currency text,initial_balance_minor bigint,final_balance_minor bigint,per_transfer_limit_minor bigint,daily_limit_minor bigint,account_status text,account_created_at timestamptz) ON COMMIT DROP;
CREATE TEMP TABLE stage_label (transfer_id uuid PRIMARY KEY,is_fraud boolean,scenario text) ON COMMIT DROP;''')
            _copy(stream, 'stage_tx', tx, tx_cols)
            _copy(stream, 'stage_income', incomes, income_cols)
            _copy(stream, 'stage_ledger', ledger, ledger_cols)
            _copy(stream, 'stage_balance', balances, balance_cols)
            _copy(stream, 'stage_label', labels, label_cols)
            # Recheck source account state under table locks; IDs/ownership and all financial fields.
            _write(stream, '''DO $guard$ BEGIN
IF EXISTS (SELECT 1 FROM stage_balance b FULL JOIN accounts a ON a.id=b.account_id
 LEFT JOIN users u ON u.id=a.owner_id
 WHERE a.id IS NULL OR b.account_id IS NULL OR a.number<>b.account_number OR a.type<>b.account_type
 OR a.currency<>b.currency OR a.balance*100<>b.initial_balance_minor OR a.status<>b.account_status
 OR a.per_transfer_limit*100<>b.per_transfer_limit_minor OR a.daily_limit*100<>b.daily_limit_minor
 OR a.created_at<>b.account_created_at OR u.role<>b.account_type
 OR (a.type='CUSTOMER' AND a.owner_id IS DISTINCT FROM b.customer_id)) THEN
 RAISE EXCEPTION 'locked account snapshot differs'; END IF;
IF EXISTS (SELECT 1 FROM (SELECT transfer_id FROM stage_tx UNION ALL SELECT transfer_id FROM stage_income) s JOIN transfers t ON t.id=s.transfer_id) THEN RAISE EXCEPTION 'transfer id already exists'; END IF;
END $guard$;''')
            _write(stream, '''CREATE SCHEMA ml AUTHORIZATION bank_owner;
REVOKE ALL ON SCHEMA ml FROM PUBLIC, bank_app, bank_report;
CREATE TABLE ml.import_manifest (dataset_sha256 text PRIMARY KEY, metadata jsonb NOT NULL, imported_at timestamptz NOT NULL DEFAULT statement_timestamp());
CREATE TABLE ml.fraud_labels (transfer_id uuid PRIMARY KEY REFERENCES public.transfers(id), is_fraud boolean NOT NULL,
 scenario text, generator_version integer NOT NULL, seed bigint NOT NULL, available_at timestamptz NOT NULL,
 provenance text NOT NULL, CHECK ((is_fraud AND scenario IS NOT NULL) OR (NOT is_fraud AND scenario IS NULL)));
ALTER TABLE ml.import_manifest OWNER TO bank_owner;
ALTER TABLE ml.fraud_labels OWNER TO bank_owner;
REVOKE ALL ON ALL TABLES IN SCHEMA ml FROM PUBLIC, bank_app, bank_report;''')
            _write(stream, '''INSERT INTO transfers (id,idempotency_key,request_hash,initiator_id,from_account_id,to_account_id,
 from_account_number,to_account_number,amount,currency,status,otp_attempts,failure_reason,created_at,updated_at,completed_at)
SELECT e.transfer_id,'hist-'||e.transfer_id::text,
 encode(sha256(convert_to(e.from_account||'|'||e.to_account||'|'||(e.amount_minor/100)::text||'.'||lpad((e.amount_minor%100)::text,2,'0')||'|'||e.currency,'UTF8')),'hex'),
 a.owner_id,e.from_account_id,e.to_account_id,e.from_account,e.to_account,e.amount_minor::numeric/100,e.currency,e.status,0,e.failure_reason,
 e.timestamp,e.timestamp,CASE WHEN e.status='COMPLETED' THEN e.timestamp ELSE NULL END
FROM (SELECT transfer_id,event_sequence,timestamp,from_account_id,to_account_id,from_account,to_account,amount_minor,currency,status,failure_reason FROM stage_tx
 UNION ALL SELECT transfer_id,event_sequence,timestamp,from_account_id,to_account_id,from_account,to_account,amount_minor,currency,status,NULL::text FROM stage_income) e
JOIN accounts a ON a.id=e.from_account_id ORDER BY e.event_sequence;''')
            _write(stream, '''INSERT INTO ledger_entries(transfer_id,account_id,direction,amount,balance_after,created_at)
SELECT transfer_id,account_id,direction,amount_minor::numeric/100,balance_after_minor::numeric/100,timestamp
FROM stage_ledger ORDER BY event_sequence, CASE direction WHEN 'DEBIT' THEN 0 ELSE 1 END;''')
            _write(stream, '''UPDATE accounts a SET balance=b.final_balance_minor::numeric/100 FROM stage_balance b WHERE a.id=b.account_id;''')
            _write(stream, f'''INSERT INTO ml.fraud_labels (transfer_id,is_fraud,scenario,generator_version,seed,available_at,provenance)
SELECT transfer_id,is_fraud,scenario,2,{int(metadata['seed'])},statement_timestamp(),'synthetic_history_v2' FROM stage_label;
INSERT INTO ml.import_manifest(dataset_sha256,metadata) VALUES ({_sql_literal(metadata['content_sha256'])},{_sql_literal(json.dumps({'generation': metadata, 'verification': verified_receipt}, sort_keys=True))}::jsonb);''')
            if failpoint:
                _write(stream, "SELECT 1/0;")
            # Verify all bank records, including original funding, before commit.
            _write(stream, f'''DO $check$ BEGIN
IF (SELECT count(*) FROM transfers)<>{baseline_transfers + len(tx) + len(incomes)} THEN RAISE EXCEPTION 'transfer count'; END IF;
IF (SELECT count(*) FROM ledger_entries)<>{baseline_ledger + len(ledger)} THEN RAISE EXCEPTION 'ledger count'; END IF;
IF (SELECT count(*) FROM ml.fraud_labels)<>{len(labels)} THEN RAISE EXCEPTION 'label count'; END IF;
IF EXISTS (SELECT 1 FROM accounts WHERE type='CUSTOMER' AND balance<0) OR (SELECT sum(balance) FROM accounts)<>0 THEN RAISE EXCEPTION 'balance totals'; END IF;
IF EXISTS (SELECT 1 FROM accounts a JOIN stage_balance b ON a.id=b.account_id WHERE a.balance*100<>b.final_balance_minor) THEN RAISE EXCEPTION 'final balance'; END IF;
IF EXISTS (SELECT 1 FROM transfers t LEFT JOIN ledger_entries e ON e.transfer_id=t.id GROUP BY t.id HAVING
 (t.status='COMPLETED' AND (count(e.id)<>2 OR count(*) FILTER(WHERE e.direction='DEBIT' AND e.account_id=t.from_account_id AND e.amount=t.amount)<>1 OR count(*) FILTER(WHERE e.direction='CREDIT' AND e.account_id=t.to_account_id AND e.amount=t.amount)<>1))
 OR (t.status<>'COMPLETED' AND count(e.id)<>0)) THEN RAISE EXCEPTION 'ledger pairs'; END IF;
IF EXISTS (SELECT 1 FROM (SELECT l.balance_after, sum(CASE l.direction WHEN 'DEBIT' THEN -l.amount ELSE l.amount END) OVER (PARTITION BY l.account_id ORDER BY l.id ROWS UNBOUNDED PRECEDING) AS calc FROM ledger_entries l) q WHERE q.calc<>q.balance_after) THEN RAISE EXCEPTION 'ledger replay'; END IF;
IF EXISTS (SELECT 1 FROM accounts a LEFT JOIN (SELECT account_id,sum(CASE direction WHEN 'DEBIT' THEN -amount ELSE amount END) AS delta FROM ledger_entries GROUP BY account_id) l ON l.account_id=a.id WHERE a.balance<>coalesce(l.delta,0)) THEN RAISE EXCEPTION 'account replay'; END IF;
IF EXISTS (SELECT 1 FROM stage_ledger l JOIN ledger_entries e ON e.transfer_id=l.transfer_id AND e.direction=l.direction WHERE e.account_id<>l.account_id OR e.amount*100<>l.amount_minor OR e.balance_after*100<>l.balance_after_minor OR e.created_at<>l.timestamp) THEN RAISE EXCEPTION 'staged ledger mismatch'; END IF;
IF EXISTS (SELECT 1 FROM (SELECT l.event_sequence, e.created_at, lag(l.event_sequence) OVER (ORDER BY e.id) AS previous_sequence, lag(e.created_at) OVER (ORDER BY e.id) AS previous_time FROM stage_ledger l JOIN ledger_entries e ON e.transfer_id=l.transfer_id AND e.direction=l.direction) q WHERE q.event_sequence < q.previous_sequence OR q.created_at < q.previous_time) THEN RAISE EXCEPTION 'ledger order mismatch'; END IF;
IF EXISTS (SELECT 1 FROM ml.fraud_labels f LEFT JOIN stage_tx t ON t.transfer_id=f.transfer_id WHERE t.transfer_id IS NULL) THEN RAISE EXCEPTION 'noncustomer label'; END IF;
IF EXISTS (SELECT 1 FROM transfers t JOIN stage_tx s ON s.transfer_id=t.id WHERE t.risk_decision IS NOT NULL OR t.risk_reasons IS NOT NULL OR t.ml_score IS NOT NULL) THEN RAISE EXCEPTION 'risk data not null'; END IF;
IF has_schema_privilege('bank_app','ml','USAGE') OR has_schema_privilege('bank_report','ml','USAGE') OR has_table_privilege('bank_app','ml.fraud_labels','SELECT') OR has_table_privilege('bank_report','ml.fraud_labels','SELECT') THEN RAISE EXCEPTION 'label privileges'; END IF;
IF (SELECT last_value FROM ledger_entries_id_seq) < (SELECT max(id) FROM ledger_entries) THEN RAISE EXCEPTION 'ledger sequence'; END IF;
END $check$;''')
            print('Financial checks passed only if transaction commits', file=sys.stderr, flush=True)
            commit_sent = True  # conservative: even a failed write may have reached the server
            _write(stream, 'COMMIT;')
            stream.close()
            code = proc.wait()
        except BaseException as exc:
            if proc.poll() is None:
                if proc.stdin and not proc.stdin.closed:
                    try:
                        proc.stdin.close()
                    except OSError:
                        pass
                proc.wait()
            if commit_sent:
                raise RuntimeError('Commit outcome unknown; inspect manifest and database before retry') from exc
            raise
        if code:
            if commit_sent:
                raise RuntimeError('Import failed or commit outcome unknown; inspect manifest and database before retry')
            raise RuntimeError('Import failed before commit; transaction rolled back on disconnect')
    print('Import committed', file=sys.stderr, flush=True)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Atomic synthetic research import')
    parser.add_argument('--database', default=TARGET)
    parser.add_argument('--dataset', type=Path, default=Path('data/full_500k_v2'))
    parser.add_argument('--receipt', type=Path, required=True)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument('--dry-run', action='store_const', const='dry-run', dest='mode')
    modes.add_argument('--apply', action='store_const', const='apply', dest='mode')
    args = parser.parse_args(argv)
    result = run_import(args.dataset, args.database, args.mode, args.receipt)
    print(json.dumps(result, default=str))


if __name__ == '__main__':
    main()
