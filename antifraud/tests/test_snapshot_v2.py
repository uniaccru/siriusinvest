import json
from datetime import datetime, timezone
from unittest.mock import patch
import subprocess
import pytest
from src.snapshot_v2 import read_history_snapshot_v2

START = datetime(2026, 9, 1, tzinfo=timezone.utc)

def completed(out):
    return subprocess.CompletedProcess([], 0, stdout=out, stderr='')

def test_refuses_unexpected_database_or_read_write_mode():
    state = {'database': 'bank', 'read_only': 'on', 'newer_entries': False, 'customers': [], 'accounts': [], 'systems': []}
    with patch('src.snapshot_v2.subprocess.run', side_effect=[completed('cid'), completed(json.dumps(state))]):
        with pytest.raises(RuntimeError, match='Unexpected database'):
            read_history_snapshot_v2(START)

def test_rejects_later_ledger():
    state = {'database': 'bank_ml_synthetic', 'read_only': 'on', 'newer_entries': True, 'customers': [], 'accounts': [], 'systems': []}
    with patch('src.snapshot_v2.subprocess.run', side_effect=[completed('cid'), completed(json.dumps(state))]):
        with pytest.raises(RuntimeError, match='ledger entries'):
            read_history_snapshot_v2(START)

def test_refuses_multiple_containers():
    with patch('src.snapshot_v2.subprocess.run', return_value=completed('one\ntwo\n')):
        with pytest.raises(RuntimeError, match='exactly one'):
            read_history_snapshot_v2(START)
