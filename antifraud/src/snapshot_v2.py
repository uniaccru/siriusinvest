"""Read an isolated database snapshot through local Docker, without secrets.

Only SELECT statements run inside a single repeatable-read, read-only transaction.
No .env values or credentials are loaded by this module.
"""
from datetime import datetime
from decimal import Decimal
import json
import subprocess
from uuid import UUID


def read_history_snapshot_v2(start):
    if start.tzinfo is None or start.utcoffset() is None:
        raise ValueError('start must be timezone aware')
    result = subprocess.run(
        ['docker', 'ps', '-q', '--filter', 'label=com.docker.compose.project=siriusinvest',
         '--filter', 'label=com.docker.compose.service=db'],
        capture_output=True, text=True, check=True,
    )
    containers = result.stdout.split()
    if len(containers) != 1:
        raise RuntimeError('Expected exactly one running SiriusInvest database container')
    sql = '''BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT json_build_object(
 'database', current_database(),
 'read_only', current_setting('transaction_read_only'),
 'newer_entries', EXISTS(SELECT 1 FROM ledger_entries WHERE created_at >= :'history_start'::timestamptz),
 'customers', (SELECT coalesce(json_agg(json_build_object('customer_id',id,'customer_created_at',created_at) ORDER BY id),'[]'::json) FROM users WHERE role='CUSTOMER'),
 'accounts', (SELECT coalesce(json_agg(json_build_object('account_id',a.id,'customer_id',a.owner_id,'number',a.number,'balance',a.balance::text,'currency',a.currency,'per_transfer_limit',a.per_transfer_limit::text,'daily_limit',a.daily_limit::text,'status',a.status,'account_created_at',a.created_at) ORDER BY a.id),'[]'::json) FROM accounts a JOIN users u ON u.id=a.owner_id WHERE a.type='CUSTOMER' AND u.role='CUSTOMER'),
 'systems', (SELECT coalesce(json_agg(json_build_object('account_id',a.id,'customer_id',a.owner_id,'number',a.number,'balance',a.balance::text,'currency',a.currency,'per_transfer_limit',a.per_transfer_limit::text,'daily_limit',a.daily_limit::text,'status',a.status,'account_created_at',a.created_at) ORDER BY a.id),'[]'::json) FROM accounts a JOIN users u ON u.id=a.owner_id WHERE a.type='SYSTEM' AND u.role='SYSTEM')
);
ROLLBACK;'''
    command = ['docker', 'exec', '-i', '-e', 'PGOPTIONS=-c default_transaction_read_only=on',
               containers[0], 'psql', '-X', '-q', '-A', '-t', '-U', 'postgres', '-d',
               'bank_ml_synthetic', '-v', 'ON_ERROR_STOP=1', '-v', 'history_start=' + start.isoformat()]
    try:
        run = subprocess.run(command, input=sql, capture_output=True, text=True, check=True)
        snapshot = json.loads(run.stdout)
    except (subprocess.CalledProcessError, json.JSONDecodeError) as exc:
        raise RuntimeError('Unable to read the synthetic database snapshot') from exc
    if snapshot['database'] != 'bank_ml_synthetic' or snapshot['read_only'] != 'on':
        raise RuntimeError('Unexpected database or transaction mode')
    if snapshot['newer_entries']:
        raise RuntimeError('Snapshot contains ledger entries at or after history start')
    if len(snapshot['systems']) != 1:
        raise RuntimeError('Expected exactly one system account')
    for customer in snapshot['customers']:
        customer['customer_id'] = UUID(customer['customer_id'])
        customer['customer_created_at'] = datetime.fromisoformat(customer['customer_created_at'])
    for account in snapshot['accounts'] + snapshot['systems']:
        account['account_id'] = UUID(account['account_id'])
        account['customer_id'] = UUID(account['customer_id'])
        account['account_created_at'] = datetime.fromisoformat(account['account_created_at'])
        for col in ('balance', 'per_transfer_limit', 'daily_limit'):
            account[col] = Decimal(account[col])
    return snapshot['customers'], snapshot['accounts'], snapshot['systems'][0]
