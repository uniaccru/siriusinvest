from datetime import datetime, timezone
import pandas as pd
import pytest
from generators.validation_v2 import validate_history_v2, HistoryValidationError


def fixture():
    start = datetime(2026, 9, 1, tzinfo=timezone.utc)
    t = pd.Timestamp(start)
    end = pd.Timestamp('2026-09-02T00:00:00Z')
    accounts = pd.DataFrame([
        dict(account_id='S',account_type='SYSTEM',currency='RUB',account_status='ACTIVE',account_created_at=t,initial_balance_minor=-10000,final_balance_minor=-15000,per_transfer_limit_minor=0,daily_limit_minor=0),
        dict(account_id='A',account_type='CUSTOMER',currency='RUB',account_status='ACTIVE',account_created_at=t,initial_balance_minor=10000,final_balance_minor=11000,per_transfer_limit_minor=10000,daily_limit_minor=10000),
        dict(account_id='B',account_type='CUSTOMER',currency='RUB',account_status='ACTIVE',account_created_at=t,initial_balance_minor=0,final_balance_minor=4000,per_transfer_limit_minor=10000,daily_limit_minor=10000)])
    transaction = pd.DataFrame([dict(transfer_id='T',timestamp=t,event_sequence=1,from_account_id='A',to_account_id='B',currency='RUB',amount_minor=4000,status='COMPLETED',failure_reason=None)])
    income = pd.DataFrame([dict(transfer_id='I',timestamp=t,event_sequence=0,from_account_id='S',to_account_id='A',currency='RUB',amount_minor=5000,status='COMPLETED',income_type='salary')])
    labels = pd.DataFrame([dict(transfer_id='T',is_fraud=False,scenario=None)])
    ledger = pd.DataFrame([
      dict(transfer_id='I',timestamp=t,event_sequence=0,account_id='S',direction='DEBIT',amount_minor=5000,balance_after_minor=-15000),
      dict(transfer_id='I',timestamp=t,event_sequence=0,account_id='A',direction='CREDIT',amount_minor=5000,balance_after_minor=15000),
      dict(transfer_id='T',timestamp=t,event_sequence=1,account_id='A',direction='DEBIT',amount_minor=4000,balance_after_minor=11000),
      dict(transfer_id='T',timestamp=t,event_sequence=1,account_id='B',direction='CREDIT',amount_minor=4000,balance_after_minor=4000)])
    return [transaction, labels, ledger, accounts, income], start, end


def check(args):
    frames,start,end=args
    return validate_history_v2(*frames,expected_count=1,expected_fraud_count=0,start=start,end=end)


def test_income_same_timestamp_and_system_balance():
    assert check(fixture())['ledger_entries'] == 4


@pytest.mark.parametrize('which', ['balance', 'limit', 'duplicate', 'chronology', 'failure_entry', 'income_source', 'label_leak'])
def test_bad_financial_cases_are_rejected(which):
    args = fixture(); (tx, labels, ledger, balances, income), *_ = args
    if which == 'balance': ledger.loc[0,'balance_after_minor'] += 1
    if which == 'limit': balances.loc[balances.account_id.eq('A'),'daily_limit_minor'] = 1
    if which == 'duplicate': ledger.loc[1,'direction'] = 'DEBIT'
    if which == 'chronology': income.loc[0,'timestamp'] = pd.Timestamp('2026-09-01T01:00:00Z')
    if which == 'failure_entry': tx.loc[0,'status'] = 'FAILED'; tx.loc[0,'failure_reason'] = 'INSUFFICIENT_FUNDS'
    if which == 'income_source': income.loc[0,'from_account_id'] = 'B'
    if which == 'label_leak': tx['is_fraud'] = False
    with pytest.raises(HistoryValidationError): check(args)
