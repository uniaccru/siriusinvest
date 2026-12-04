"""Validate a generated dataset without touching banking tables."""
from __future__ import annotations

import hashlib
from datetime import datetime
from typing import Any

import numpy as np
import pandas as pd
from pandas.api.types import is_bool_dtype, is_integer_dtype


class HistoryValidationError(ValueError):
    """The generated dataset violates a financial or structural invariant."""


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise HistoryValidationError(message)


def _columns(frame: pd.DataFrame, required: set[str], name: str) -> None:
    _require(required.issubset(frame.columns), f"{name}: missing required columns")
    _require(not frame.columns.duplicated().any(), f"{name}: duplicate columns")


def _utc(frame: pd.DataFrame, column: str, name: str) -> None:
    dtype = frame[column].dtype
    _require(isinstance(dtype, pd.DatetimeTZDtype) and str(dtype.tz) == "UTC",
             f"{name}.{column}: expected UTC datetime")
    _require(not frame[column].isna().any(), f"{name}.{column}: null timestamp")


def _money(frame: pd.DataFrame, column: str, name: str) -> None:
    values = frame[column]
    _require(is_integer_dtype(values.dtype) and not is_bool_dtype(values.dtype),
             f"{name}.{column}: expected integer minor units")
    _require(not values.isna().any(), f"{name}.{column}: null amount")


def validate_history(
    transactions: pd.DataFrame, labels: pd.DataFrame, ledger: pd.DataFrame,
    balances: pd.DataFrame, *, expected_count: int, expected_fraud_count: int,
    start: datetime | str, end: datetime | str,
) -> dict[str, Any]:
    """Validate identity, temporal ordering, double entry and every account balance.

    ``balances`` contains every eligible input account, including unused accounts.
    Rows in ``transactions`` must be in execution order; timestamp ties retain that
    order. Intermediate balances are checked against this execution order.
    """
    _columns(transactions, {"transfer_id", "timestamp", "from_account_id", "to_account_id", "amount_minor", "currency", "status"}, "transactions")
    _columns(labels, {"transfer_id", "is_fraud", "scenario"}, "labels")
    _columns(ledger, {"transfer_id", "timestamp", "account_id", "direction", "amount_minor", "balance_after_minor"}, "ledger")
    _columns(balances, {"account_id", "initial_balance_minor", "final_balance_minor", "currency"}, "balances")
    _require(expected_count >= 0 and 0 <= expected_fraud_count <= expected_count, "invalid expected counts")
    _require(len(transactions) == expected_count and len(labels) == expected_count, "incorrect operation or label count")
    for frame, col, name in [(transactions, "transfer_id", "transactions"), (labels, "transfer_id", "labels"), (balances, "account_id", "balances")]:
        _require(not frame[col].isna().any() and not frame[col].duplicated().any(), f"{name}: null or duplicate identifier")
    _require(set(transactions.transfer_id) == set(labels.transfer_id), "label transfer IDs do not match transactions")
    _require(is_bool_dtype(labels.is_fraud.dtype) and not labels.is_fraud.isna().any(), "is_fraud must be non-null boolean")
    _require(int(labels.is_fraud.sum()) == expected_fraud_count, "incorrect fraud count")
    _require(not labels.loc[labels.is_fraud, "scenario"].isna().any(), "fraud scenario missing")
    _require(not labels.loc[~labels.is_fraud, "scenario"].notna().any(), "non-fraud labels must not have a scenario")
    _utc(transactions, "timestamp", "transactions")
    _utc(ledger, "timestamp", "ledger")
    start_ts, end_ts = pd.Timestamp(start), pd.Timestamp(end)
    _require(start_ts.tzinfo is not None and end_ts.tzinfo is not None and start_ts < end_ts, "invalid timezone-aware interval")
    start_ts, end_ts = start_ts.tz_convert("UTC"), end_ts.tz_convert("UTC")
    _require(transactions.timestamp.is_monotonic_increasing, "transactions are not in chronological order")
    _require(bool(((transactions.timestamp >= start_ts) & (transactions.timestamp < end_ts)).all()), "timestamp outside interval")
    for frame, col, name in [(transactions, "amount_minor", "transactions"), (ledger, "amount_minor", "ledger"), (ledger, "balance_after_minor", "ledger"), (balances, "initial_balance_minor", "balances"), (balances, "final_balance_minor", "balances")]:
        _money(frame, col, name)
    _require(bool((transactions.amount_minor > 0).all()), "transfer amount must be positive")
    _require(bool((balances.initial_balance_minor >= 0).all()) and bool((balances.final_balance_minor >= 0).all()), "negative account balance")
    _require(not transactions[["from_account_id", "to_account_id", "currency", "status"]].isna().any().any(), "null transaction fields")
    _require(bool(transactions.status.isin(["COMPLETED", "REJECTED", "FAILED"]).all()), "unknown transaction status")
    _require(bool((transactions.from_account_id != transactions.to_account_id).all()), "transfer to same account")
    account_currency = balances.set_index("account_id").currency
    _require(not account_currency.isna().any(), "null account currency")
    src = transactions.from_account_id.map(account_currency)
    dst = transactions.to_account_id.map(account_currency)
    _require(not src.isna().any() and not dst.isna().any(), "unknown account")
    _require(bool((src.eq(transactions.currency) & dst.eq(transactions.currency)).all()), "currency mismatch")
    # Reject possible int64 cumsum overflow before vectorized financial calculations.
    max_initial = int(balances.initial_balance_minor.max()) if len(balances) else 0
    amount_sum = sum(map(int, transactions.amount_minor))
    _require(max_initial + amount_sum <= np.iinfo(np.int64).max, "integer balance overflow risk")
    # Optional source-account fields allow independent replay of the admission rules.
    if "account_status" in balances:
        status = balances.set_index("account_id").account_status
        _require(not status.isna().any(), "null account status")
        _require(bool((transactions.from_account_id.map(status).eq("ACTIVE") &
                       transactions.to_account_id.map(status).eq("ACTIVE")).all()), "inactive account used")
    if "account_created_at" in balances:
        _utc(balances, "account_created_at", "balances")
        creation = balances.set_index("account_id").account_created_at
        _require(bool((transactions.timestamp.ge(transactions.from_account_id.map(creation)) &
                       transactions.timestamp.ge(transactions.to_account_id.map(creation))).all()), "account used before creation")
    for col in ("per_transfer_limit_minor", "daily_limit_minor"):
        if col in balances:
            _money(balances, col, "balances")
            _require(bool((balances[col] >= 0).all()), "negative account limit")
    accepted = transactions.loc[transactions.status.eq("COMPLETED")]
    if "per_transfer_limit_minor" in balances and not accepted.empty:
        limits = balances.set_index("account_id").per_transfer_limit_minor
        _require(bool(accepted.amount_minor.le(accepted.from_account_id.map(limits)).all()), "per-transfer limit exceeded")
    if "daily_limit_minor" in balances and not accepted.empty:
        limits = balances.set_index("account_id").daily_limit_minor
        days = accepted.timestamp.dt.floor("D")
        daily = accepted.groupby([accepted.from_account_id, days], sort=False).amount_minor.cumsum()
        _require(bool(daily.le(accepted.from_account_id.map(limits)).all()), "daily limit exceeded")
    completed = transactions.loc[transactions.status == "COMPLETED"].copy()
    _require(len(ledger) == 2 * len(completed), "completed transfers require exactly two entries")
    _require(not ledger[["transfer_id", "account_id", "direction"]].isna().any().any(), "null ledger identity")
    _require(not ledger.duplicated(["transfer_id", "direction"]).any(), "duplicate ledger direction")
    _require(bool(ledger.direction.isin(["DEBIT", "CREDIT"]).all()), "unknown ledger direction")
    # Join to completed transactions only: prevents entries on rejected/failed transfers.
    order = completed.reset_index(drop=True).reset_index(names="sequence")
    matched = ledger.merge(order, on="transfer_id", how="left", suffixes=("_entry", "_transfer"), validate="many_to_one")
    _require(not matched.sequence.isna().any(), "entry for unknown or non-completed transfer")
    expected_account = matched.from_account_id.where(matched.direction.eq("DEBIT"), matched.to_account_id)
    _require(bool(matched.account_id.eq(expected_account).all()), "ledger account/direction mismatch")
    _require(bool(matched.amount_minor_entry.eq(matched.amount_minor_transfer).all()), "ledger amount mismatch")
    _require(bool(matched.timestamp_entry.eq(matched.timestamp_transfer).all()), "ledger timestamp mismatch")
    matched = matched.sort_values("sequence", kind="stable")
    initial = balances.set_index("account_id").initial_balance_minor
    if matched.empty:
        delta = pd.Series(dtype="int64")
    else:
        matched["delta"] = matched.amount_minor_entry.where(matched.direction.eq("CREDIT"), -matched.amount_minor_entry)
        computed = matched.account_id.map(initial) + matched.groupby("account_id", sort=False).delta.cumsum()
        _require(bool((computed >= 0).all()), "negative intermediate balance")
        _require(bool(computed.eq(matched.balance_after_minor).all()), "balance_after mismatch")
        delta = matched.groupby("account_id", sort=False).delta.sum()
    actual_final = balances.initial_balance_minor + balances.account_id.map(delta).fillna(0).astype("int64")
    _require(bool(actual_final.eq(balances.final_balance_minor).all()), "final account balance mismatch")
    _require(sum(map(int, balances.initial_balance_minor)) == sum(map(int, balances.final_balance_minor)), "funds not conserved")
    return {"operations": len(transactions), "fraud": int(labels.is_fraud.sum()),
            "completed": len(completed), "ledger_entries": len(ledger), "accounts": len(balances)}


class _DigestWriter:
    def __init__(self) -> None:
        self.digest = hashlib.sha256()

    def write(self, text: str) -> int:
        data = text.encode("utf-8")
        self.digest.update(data)
        return len(text)


def deterministic_digest(transactions: pd.DataFrame, labels: pd.DataFrame,
                         ledger: pd.DataFrame, balances: pd.DataFrame) -> str:
    """SHA-256 of ordered, UTF-8 CSV representations, including names and columns.

    This is a reproducibility check for equivalent in-memory datasets and library
    versions; compare the digest of two independent runs with the same inputs.
    """
    writer = _DigestWriter()
    for name, frame in (("transactions", transactions), ("labels", labels), ("ledger", ledger), ("balances", balances)):
        writer.write(f"\n---{name}---\n")
        frame.to_csv(writer, index=False, lineterminator="\n")
    return writer.digest.hexdigest()
