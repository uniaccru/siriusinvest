"""Read-only access to the isolated synthetic dataset.

This connection-level guard is defense in depth, not a substitute for a database
role with SELECT-only privileges. Do not use this module for financial writes.
"""

from contextlib import contextmanager
from typing import TYPE_CHECKING, Iterator

import psycopg
from psycopg.rows import dict_row

if TYPE_CHECKING:
    from config import Settings

ALLOWED_DATABASE = "bank_ml_synthetic"


class UnsafeDatabaseError(RuntimeError):
    """The connection is not the expected read-only synthetic database."""


@contextmanager
def _read_only_connection(settings: "Settings") -> Iterator[psycopg.Connection]:
    # Reject before any network call, including an explicit deny of all other DBs.
    if settings.db_name != ALLOWED_DATABASE:
        raise UnsafeDatabaseError("Only bank_ml_synthetic is allowed")
    conn = psycopg.connect(
        host=settings.db_host,
        port=settings.db_port,
        dbname=settings.db_name,
        user=settings.db_user,
        password=settings.db_password,
        connect_timeout=5,
        application_name="siriusinvest-antifraud-reader",
        options="-c default_transaction_read_only=on",
        autocommit=False,
        row_factory=dict_row,
    )
    try:
        # psycopg issues SET TRANSACTION READ ONLY at the start of the transaction.
        conn.read_only = True
        conn.isolation_level = psycopg.IsolationLevel.REPEATABLE_READ
        state = conn.execute(
            "SELECT current_database() AS database_name, "
            "current_setting('transaction_read_only') AS read_only"
        ).fetchone()
        if not state or state["database_name"] != ALLOWED_DATABASE or state["read_only"] != "on":
            raise UnsafeDatabaseError("Connected database or transaction mode is unsafe")
        yield conn
    finally:
        # Roll back even successful reads; there is never a commit.
        try:
            conn.rollback()
        finally:
            conn.close()


def _customers(conn: psycopg.Connection) -> list[dict]:
    return conn.execute(
        "SELECT id AS customer_id, created_at AS customer_created_at "
        "FROM users WHERE role = 'CUSTOMER' ORDER BY id"
    ).fetchall()


def read_customers(settings: "Settings") -> list[dict]:
    """Return CUSTOMER UUIDs and creation dates, including users without accounts."""
    with _read_only_connection(settings) as conn:
        return _customers(conn)


def _accounts(conn: psycopg.Connection) -> list[dict]:
    return conn.execute(
        "SELECT a.id AS account_id, a.owner_id AS customer_id, a.number, a.balance, "
        "a.currency, a.per_transfer_limit, a.daily_limit, a.status, "
        "a.created_at AS account_created_at, u.created_at AS customer_created_at "
        "FROM accounts a JOIN users u ON u.id = a.owner_id "
        "WHERE a.type = 'CUSTOMER' AND u.role = 'CUSTOMER' ORDER BY a.id"
    ).fetchall()


def read_customer_accounts(settings: "Settings") -> list[dict]:
    """Return customer-owned accounts without selecting sensitive user columns."""
    with _read_only_connection(settings) as conn:
        return _accounts(conn)


def read_snapshot(settings: "Settings") -> tuple[list[dict], list[dict]]:
    """Read both tables from one repeatable-read snapshot."""
    with _read_only_connection(settings) as conn:
        return _customers(conn), _accounts(conn)



def read_history_snapshot(settings: "Settings", start):
    """Reject current balances that include ledger entries in the simulated period."""
    with _read_only_connection(settings) as conn:
        state = conn.execute(
            "SELECT EXISTS (SELECT 1 FROM ledger_entries WHERE created_at >= %s) AS newer_entries",
            (start,),
        ).fetchone()
        if not state or state["newer_entries"]:
            raise UnsafeDatabaseError("Current balances cannot be used as opening balances for this start")
        return _customers(conn), _accounts(conn)


def main() -> int:
    """Check access without displaying customer records or connection secrets."""
    from config import Settings

    try:
        settings = Settings.load()
        customers, accounts = read_snapshot(settings)
    except (ValueError, UnsafeDatabaseError, psycopg.Error):
        print("Read-only connection check failed; check local settings and database permissions.")
        return 1
    print(f"Read-only connection OK: customers={len(customers)}, customer_accounts={len(accounts)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
