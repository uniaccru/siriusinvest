from types import SimpleNamespace
from unittest.mock import Mock

import pytest
from src import database


def settings(name="bank_ml_synthetic"):
    return SimpleNamespace(db_host="localhost", db_port=5432, db_name=name,
                           db_user="test", db_password="not-a-secret")


def mock_connection(monkeypatch, state=None):
    conn = Mock()
    conn.execute.return_value.fetchone.return_value = state or {
        "database_name": "bank_ml_synthetic", "read_only": "on"
    }
    conn.execute.return_value.fetchall.return_value = [{"customer_id": "test"}]
    connect = Mock(return_value=conn)
    monkeypatch.setattr(database.psycopg, "connect", connect)
    return conn, connect


@pytest.mark.parametrize("name", ["bank", "bank_synthetic", "other", "BANK_ML_SYNTHETIC"])
def test_rejects_other_databases_without_connecting(monkeypatch, name):
    conn, connect = mock_connection(monkeypatch)
    with pytest.raises(database.UnsafeDatabaseError):
        database.read_customers(settings(name))
    connect.assert_not_called()


def test_read_is_explicitly_read_only_and_releases_connection(monkeypatch):
    conn, connect = mock_connection(monkeypatch)
    assert database.read_customer_accounts(settings()) == [{"customer_id": "test"}]
    assert conn.read_only is True
    assert connect.call_args.kwargs["options"] == "-c default_transaction_read_only=on"
    assert connect.call_args.kwargs["dbname"] == "bank_ml_synthetic"
    conn.rollback.assert_called_once()
    conn.close.assert_called_once()
    conn.commit.assert_not_called()
    query = conn.execute.call_args_list[-1].args[0].lower()
    assert "password_hash" not in query and "hmac_secret" not in query and "full_name" not in query
    assert "a.type = 'customer'" in query and "u.role = 'customer'" in query


@pytest.mark.parametrize("state", [
    {"database_name": "bank", "read_only": "on"},
    {"database_name": "bank_ml_synthetic", "read_only": "off"},
])
def test_runtime_state_mismatch_refused(monkeypatch, state):
    conn, _ = mock_connection(monkeypatch, state)
    with pytest.raises(database.UnsafeDatabaseError):
        database.read_customers(settings())
    assert conn.execute.call_count == 1
    conn.close.assert_called_once()
    conn.rollback.assert_called_once()


def test_query_error_still_closes_connection(monkeypatch):
    conn, _ = mock_connection(monkeypatch)
    conn.execute.side_effect = [conn.execute.return_value, RuntimeError("query failed")]
    with pytest.raises(RuntimeError):
        database.read_customers(settings())
    conn.close.assert_called_once()
    conn.rollback.assert_called_once()


def test_snapshot_reads_both_collections_on_one_connection(monkeypatch):
    conn, connect = mock_connection(monkeypatch)
    customers, accounts = database.read_snapshot(settings())
    assert customers == accounts == [{"customer_id": "test"}]
    connect.assert_called_once()
    assert conn.isolation_level == database.psycopg.IsolationLevel.REPEATABLE_READ
    assert conn.execute.call_count == 3
    conn.rollback.assert_called_once()
    conn.commit.assert_not_called()


def test_history_snapshot_rejects_later_ledger_entries(monkeypatch):
    conn, _ = mock_connection(monkeypatch)
    state_result, history_result = Mock(), Mock()
    state_result.fetchone.return_value = {"database_name": "bank_ml_synthetic", "read_only": "on"}
    history_result.fetchone.return_value = {"newer_entries": True}
    conn.execute.side_effect = [state_result, history_result]
    with pytest.raises(database.UnsafeDatabaseError):
        database.read_history_snapshot(settings(), "2026-09-01T00:00:00Z")
    assert conn.execute.call_count == 2
    conn.rollback.assert_called_once()
    conn.close.assert_called_once()
