"""Opt-in PostgreSQL integration tests, isolated from all pre-existing databases.

RUN_POSTGRES_IMPORTER_INTEGRATION=1 enables creation of unique throwaway DBs.
Only a DB successfully created by this fixture is ever dropped by the fixture.
"""
from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import subprocess
from uuid import uuid4

import pandas as pd
import pytest
from generators.validation_v2 import deterministic_digest_v2

pytestmark = pytest.mark.skipif(os.environ.get('RUN_POSTGRES_IMPORTER_INTEGRATION') != '1',
                                reason='explicit opt-in required for temporary PostgreSQL database')
ROOT = Path(__file__).resolve().parents[2]
START = '2026-09-01T00:00:00+00:00'
END = '2026-11-30T00:00:00+00:00'
SYS_USER, U1, U2 = [f'00000000-0000-4000-8000-{i:012d}' for i in (1, 2, 3)]
SYS, A, B = [f'00000000-0000-4000-8000-{i:012d}' for i in (10, 11, 12)]
INIT1, INIT2, INCOME, TX_OK, TX_FAIL = [f'00000000-0000-4000-8000-{i:012d}' for i in (20, 21, 22, 23, 24)]
SYSTEM_NUMBER, A_NUMBER, B_NUMBER = '30100000000000000000', '40817000000000000001', '40817000000000000002'


def docker_container():
    p = subprocess.run(['docker', 'ps', '-q', '--filter', 'label=com.docker.compose.project=siriusinvest',
                        '--filter', 'label=com.docker.compose.service=db'], text=True, capture_output=True, check=True)
    ids = p.stdout.split()
    if len(ids) != 1:
        raise RuntimeError('Expected exactly one SiriusInvest database container')
    return ids[0]


def psql(container, database, sql, *, check=True):
    return subprocess.run(['docker', 'exec', '-i', container, 'psql', '-X', '-q', '-A', '-t',
                           '-U', 'postgres', '-d', database, '-v', 'ON_ERROR_STOP=1'],
                          input=sql, text=True, capture_output=True, check=check)


@pytest.fixture
def temporary_db():
    container = docker_container()
    # Random name and CREATE without IF NOT EXISTS guarantee we never adopt an existing DB.
    name = f'test_bank_history_{uuid4().hex[:16]}_synthetic'
    created = False
    try:
        psql(container, 'postgres', f'CREATE DATABASE "{name}" OWNER bank_owner;')
        created = True
        migrations = ROOT / 'src/main/resources/db/changelog/changes'
        schema = (migrations / '001-schema.sql').read_text() + '\n' + (migrations / '002-security.sql').read_text()
        psql(container, name, schema)
        initial = f"""
        INSERT INTO users(id,username,password_hash,role,full_name,hmac_secret,created_at) VALUES
          ('{SYS_USER}','test_system','placeholder','SYSTEM','synthetic','synthetic','2025-01-01Z'),
          ('{U1}','test_1','placeholder','CUSTOMER','synthetic','synthetic','2025-01-01Z'),
          ('{U2}','test_2','placeholder','CUSTOMER','synthetic','synthetic','2025-01-01Z');
        INSERT INTO accounts(id,number,owner_id,type,currency,balance,status,per_transfer_limit,daily_limit,created_at) VALUES
          ('{SYS}','{SYSTEM_NUMBER}','{SYS_USER}','SYSTEM','RUB',-200,'ACTIVE',1000000,2000000,'2025-01-01Z'),
          ('{A}','{A_NUMBER}','{U1}','CUSTOMER','RUB',100,'ACTIVE',1000000,2000000,'2025-01-01Z'),
          ('{B}','{B_NUMBER}','{U2}','CUSTOMER','RUB',100,'ACTIVE',1000000,2000000,'2025-01-01Z');
        INSERT INTO transfers(id,idempotency_key,request_hash,initiator_id,from_account_id,to_account_id,from_account_number,to_account_number,amount,currency,status,otp_attempts,created_at,updated_at,completed_at) VALUES
          ('{INIT1}','init1',repeat('0',64),'{SYS_USER}','{SYS}','{A}','{SYSTEM_NUMBER}','{A_NUMBER}',100,'RUB','COMPLETED',0,'2026-08-31Z','2026-08-31Z','2026-08-31Z'),
          ('{INIT2}','init2',repeat('0',64),'{SYS_USER}','{SYS}','{B}','{SYSTEM_NUMBER}','{B_NUMBER}',100,'RUB','COMPLETED',0,'2026-08-31Z','2026-08-31Z','2026-08-31Z');
        INSERT INTO ledger_entries(transfer_id,account_id,direction,amount,balance_after,created_at) VALUES
          ('{INIT1}','{SYS}','DEBIT',100,-100,'2026-08-31Z'),('{INIT1}','{A}','CREDIT',100,100,'2026-08-31Z'),
          ('{INIT2}','{SYS}','DEBIT',100,-200,'2026-08-31Z'),('{INIT2}','{B}','CREDIT',100,100,'2026-08-31Z');
        """
        psql(container, name, initial)
        yield container, name
    finally:
        if created:
            # This exact high-entropy name was successfully created by this fixture.
            psql(container, 'postgres', f'DROP DATABASE "{name}";')


def _dataset(path: Path):
    opening = pd.Timestamp('2025-01-01', tz='UTC')
    t0, t1, t2 = [pd.Timestamp(f'2026-09-{day:02d}T12:00:00Z') for day in (10, 11, 12)]
    trans = pd.DataFrame([
        dict(transfer_id=TX_OK, event_sequence=1, timestamp=t1, from_account_id=A, to_account_id=B,
             from_account=A_NUMBER, to_account=B_NUMBER, amount_minor=1501, currency='RUB', status='COMPLETED', failure_reason=None),
        dict(transfer_id=TX_FAIL, event_sequence=2, timestamp=t2, from_account_id=B, to_account_id=A,
             from_account=B_NUMBER, to_account=A_NUMBER, amount_minor=90000, currency='RUB', status='FAILED', failure_reason='INSUFFICIENT_FUNDS')])
    labels = pd.DataFrame([dict(transfer_id=TX_OK, is_fraud=False, scenario=None),
                           dict(transfer_id=TX_FAIL, is_fraud=True, scenario='unusual_amount')])
    ledger = pd.DataFrame([
        dict(transfer_id=INCOME, event_sequence=0, timestamp=t0, account_id=SYS, direction='DEBIT', amount_minor=5000, balance_after_minor=-25000),
        dict(transfer_id=INCOME, event_sequence=0, timestamp=t0, account_id=A, direction='CREDIT', amount_minor=5000, balance_after_minor=15000),
        dict(transfer_id=TX_OK, event_sequence=1, timestamp=t1, account_id=A, direction='DEBIT', amount_minor=1501, balance_after_minor=13499),
        dict(transfer_id=TX_OK, event_sequence=1, timestamp=t1, account_id=B, direction='CREDIT', amount_minor=1501, balance_after_minor=11501)])
    balances = pd.DataFrame([
        dict(account_id=SYS, customer_id=None, account_type='SYSTEM', account_number=SYSTEM_NUMBER, currency='RUB',
             initial_balance_minor=-20000, final_balance_minor=-25000, per_transfer_limit_minor=100000000,
             daily_limit_minor=200000000, account_status='ACTIVE', account_created_at=opening),
        dict(account_id=A, customer_id=U1, account_type='CUSTOMER', account_number=A_NUMBER, currency='RUB',
             initial_balance_minor=10000, final_balance_minor=13499, per_transfer_limit_minor=100000000,
             daily_limit_minor=200000000, account_status='ACTIVE', account_created_at=opening),
        dict(account_id=B, customer_id=U2, account_type='CUSTOMER', account_number=B_NUMBER, currency='RUB',
             initial_balance_minor=10000, final_balance_minor=11501, per_transfer_limit_minor=100000000,
             daily_limit_minor=200000000, account_status='ACTIVE', account_created_at=opening)])
    income = pd.DataFrame([dict(transfer_id=INCOME, event_sequence=0, timestamp=t0, from_account_id=SYS, to_account_id=A,
                                from_account=SYSTEM_NUMBER, to_account=A_NUMBER, amount_minor=5000, currency='RUB',
                                status='COMPLETED', income_type='salary')])
    frames = trans, labels, ledger, balances, income
    path.mkdir()
    for frame, name in zip(frames, ['transactions', 'fraud_labels', 'ledger_entries', 'final_balances', 'income_transfers'], strict=True):
        frame.to_parquet(path / (name + '.parquet'), index=False)
    # Hash after Parquet round-trip, exactly as dry-run consumes it.
    frames = tuple(pd.read_parquet(path / (name + '.parquet')) for name in ['transactions','fraud_labels','ledger_entries','final_balances','income_transfers'])
    (path / 'generation_metadata.json').write_text(json.dumps(dict(version=2, seed=42, count=2, fraud_count=1,
                start=START, end=END, content_sha256=deterministic_digest_v2(*frames))))
    return path


def _invoke(dataset, database, mode, receipt, failpoint=False):
    from importers.postgres_importer import run_import
    return run_import(dataset, database, mode, receipt, test_mode=True, failpoint=failpoint)


def test_full_import_repeat_constraints_and_sequence(temporary_db, tmp_path):
    container, name = temporary_db
    dataset, receipt = _dataset(tmp_path / 'dataset'), tmp_path / 'receipt.json'
    _invoke(dataset, name, 'dry-run', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '2'
    _invoke(dataset, name, 'apply', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '5'
    assert psql(container, name, 'SELECT count(*) FROM ledger_entries;').stdout.strip() == '8'
    assert psql(container, name, 'SELECT count(*) FROM ml.fraud_labels;').stdout.strip() == '2'
    assert psql(container, name, f"SELECT count(*) FROM ml.fraud_labels WHERE transfer_id IN ('{INCOME}','{INIT1}','{INIT2}');").stdout.strip() == '0'
    assert psql(container, name, f"SELECT count(*) FROM transfers WHERE id IN ('{TX_OK}','{TX_FAIL}','{INCOME}') AND (risk_decision IS NOT NULL OR risk_reasons IS NOT NULL OR ml_score IS NOT NULL);").stdout.strip() == '0'
    assert psql(container, name, "SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal AND tgenabled <> 'D' AND tgname IN ('trg_ledger_append_only','trg_ledger_no_truncate','trg_audit_append_only','trg_audit_no_truncate');").stdout.strip() == '4'
    assert psql(container, name, f"SELECT balance FROM accounts WHERE id='{SYS}';").stdout.strip() == '-250.00'
    assert psql(container, name, f"SELECT initiator_id FROM transfers WHERE id='{INCOME}';").stdout.strip() == SYS_USER
    assert psql(container, name, f"SELECT initiator_id FROM transfers WHERE id='{TX_OK}';").stdout.strip() == U1
    ordered = psql(container, name, f"SELECT transfer_id FROM ledger_entries WHERE transfer_id IN ('{INCOME}','{TX_OK}') ORDER BY id;").stdout.split()
    assert ordered == [INCOME, INCOME, TX_OK, TX_OK]
    h = hashlib.sha256(f'{A_NUMBER}|{B_NUMBER}|15.01|RUB'.encode()).hexdigest()
    assert psql(container, name, f"SELECT request_hash FROM transfers WHERE id='{TX_OK}';").stdout.strip() == h
    assert psql(container, name, "SELECT has_schema_privilege('bank_app','ml','USAGE');").stdout.strip() == 'f'
    assert psql(container, name, "SELECT has_schema_privilege('bank_report','ml','USAGE');").stdout.strip() == 'f'
    assert psql(container, name, f"SELECT count(*) FROM ledger_entries WHERE transfer_id='{TX_FAIL}';").stdout.strip() == '0'
    assert psql(container, name, "SELECT sum(balance) FROM accounts;").stdout.strip() == '0.00'
    assert psql(container, name, f"SELECT balance FROM accounts WHERE id='{A}';").stdout.strip() == '134.99'
    assert psql(container, name, f"SELECT balance FROM accounts WHERE id='{B}';").stdout.strip() == '115.01'
    assert psql(container, name, "SELECT bool_and(a.balance = x.net) FROM accounts a JOIN (SELECT account_id, sum(CASE direction WHEN 'DEBIT' THEN -amount ELSE amount END) AS net FROM ledger_entries GROUP BY account_id) x ON x.account_id=a.id;").stdout.strip() == 't'
    assert psql(container, name, "INSERT INTO ml.fraud_labels (transfer_id,is_fraud,scenario,generator_version,seed,available_at,provenance) VALUES ('00000000-0000-4000-8000-999999999999',false,NULL,2,42,now(),'test');", check=False).returncode != 0
    assert psql(container, name, 'UPDATE ledger_entries SET amount=amount;', check=False).returncode != 0
    assert psql(container, name, "SELECT nextval(pg_get_serial_sequence('ledger_entries','id')) > (SELECT max(id) FROM ledger_entries);").stdout.strip() == 't'
    with pytest.raises((ValueError, RuntimeError, subprocess.CalledProcessError)):
        _invoke(dataset, name, 'apply', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '5'


def test_injected_failure_rolls_back_everything(temporary_db, tmp_path):
    container, name = temporary_db
    dataset, receipt = _dataset(tmp_path / 'dataset'), tmp_path / 'receipt.json'
    _invoke(dataset, name, 'dry-run', receipt)
    with pytest.raises((ValueError, RuntimeError, subprocess.CalledProcessError)):
        _invoke(dataset, name, 'apply', receipt, failpoint=True)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '2'
    assert psql(container, name, 'SELECT count(*) FROM ledger_entries;').stdout.strip() == '4'
    assert psql(container, name, f"SELECT balance FROM accounts WHERE id='{SYS}';").stdout.strip() == '-200.00'
    assert psql(container, name, "SELECT to_regclass('ml.fraud_labels') IS NULL;").stdout.strip() == 't'


def test_snapshot_mismatch_refused_without_writes(temporary_db, tmp_path):
    container, name = temporary_db
    dataset, receipt = _dataset(tmp_path / 'dataset'), tmp_path / 'receipt.json'
    psql(container, name, f"UPDATE accounts SET balance = balance + 1 WHERE id='{A}';")
    with pytest.raises((ValueError, RuntimeError, subprocess.CalledProcessError)):
        _invoke(dataset, name, 'dry-run', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '2'
    assert psql(container, name, 'SELECT count(*) FROM ledger_entries;').stdout.strip() == '4'


def test_duplicate_labels_refused(temporary_db, tmp_path):
    container, name = temporary_db
    dataset, receipt = _dataset(tmp_path / 'dataset'), tmp_path / 'receipt.json'
    labels = pd.read_parquet(dataset / 'fraud_labels.parquet')
    labels.loc[1, 'transfer_id'] = labels.loc[0, 'transfer_id']
    labels.to_parquet(dataset / 'fraud_labels.parquet', index=False)
    frames = tuple(pd.read_parquet(dataset / (n + '.parquet')) for n in ('transactions','fraud_labels','ledger_entries','final_balances','income_transfers'))
    metadata_path = dataset / 'generation_metadata.json'
    metadata = json.loads(metadata_path.read_text())
    metadata['content_sha256'] = deterministic_digest_v2(*frames)
    metadata_path.write_text(json.dumps(metadata))
    with pytest.raises((ValueError, RuntimeError, subprocess.CalledProcessError)):
        _invoke(dataset, name, 'dry-run', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '2'
    assert psql(container, name, 'SELECT count(*) FROM ledger_entries;').stdout.strip() == '4'


def test_seed_transfer_change_after_dry_run_is_refused(temporary_db, tmp_path):
    container, name = temporary_db
    dataset, receipt = _dataset(tmp_path / 'dataset'), tmp_path / 'receipt.json'
    _invoke(dataset, name, 'dry-run', receipt)
    # Keep row count and balances unchanged, alter a previously validated seed row.
    psql(container, name, f"UPDATE transfers SET failure_reason='altered-in-isolated-test' WHERE id='{INIT1}';")
    with pytest.raises((ValueError, RuntimeError, subprocess.CalledProcessError)):
        _invoke(dataset, name, 'apply', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '2'
    assert psql(container, name, 'SELECT count(*) FROM ledger_entries;').stdout.strip() == '4'


def test_raw_file_change_after_receipt_is_refused(temporary_db, tmp_path):
    container, name = temporary_db
    dataset, receipt = _dataset(tmp_path / 'dataset'), tmp_path / 'receipt.json'
    _invoke(dataset, name, 'dry-run', receipt)
    # Whitespace preserves valid JSON and the dataset's logical digest, but changes raw SHA-256.
    meta = dataset / 'generation_metadata.json'
    meta.write_text(meta.read_text() + ' \n')
    with pytest.raises((ValueError, RuntimeError, subprocess.CalledProcessError)):
        _invoke(dataset, name, 'apply', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '2'
    assert psql(container, name, 'SELECT count(*) FROM ledger_entries;').stdout.strip() == '4'


def test_unsafe_copy_payload_refused_before_any_database_writes(temporary_db, tmp_path):
    container, name = temporary_db
    dataset, receipt = _dataset(tmp_path / 'dataset'), tmp_path / 'receipt.json'
    labels = pd.read_parquet(dataset / 'fraud_labels.parquet')
    labels.loc[1, 'scenario'] = 'unusual_amount\n\\.\nSELECT 1;'
    labels.to_parquet(dataset / 'fraud_labels.parquet', index=False)
    frames = tuple(pd.read_parquet(dataset / (n + '.parquet')) for n in ('transactions','fraud_labels','ledger_entries','final_balances','income_transfers'))
    metadata_path = dataset / 'generation_metadata.json'
    metadata = json.loads(metadata_path.read_text())
    metadata['content_sha256'] = deterministic_digest_v2(*frames)
    metadata_path.write_text(json.dumps(metadata))
    with pytest.raises(ValueError, match='Unsafe COPY text'):
        _invoke(dataset, name, 'dry-run', receipt)
    assert psql(container, name, 'SELECT count(*) FROM transfers;').stdout.strip() == '2'
    assert psql(container, name, 'SELECT count(*) FROM ledger_entries;').stdout.strip() == '4'
