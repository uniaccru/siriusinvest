import hashlib
from decimal import Decimal
from pathlib import Path
import pytest
from importers.postgres_importer import check_target, java_request_hash, _minor, _sql_literal


def test_java_request_hash_decimal_canonical():
    source, target = '40817000000000000001', '40817000000000000002'
    expected = hashlib.sha256(f'{source}|{target}|15.01|RUB'.encode()).hexdigest()
    assert java_request_hash(source, target, 1501, 'RUB') == expected
    assert java_request_hash(source, target, 100, 'RUB') == hashlib.sha256(f'{source}|{target}|1.00|RUB'.encode()).hexdigest()
    with pytest.raises(ValueError):
        java_request_hash(source, target, 0, 'RUB')


def test_money_precision_does_not_use_float():
    assert _minor(Decimal('1234567890123.09')) == 123456789012309
    assert _minor(Decimal('-3.25')) == -325
    with pytest.raises(ValueError):
        _minor(Decimal('1.001'))


@pytest.mark.parametrize('name', ['bank', 'bank_synthetic', 'bank_ml_synthetic', 'postgres', 'test_bank_history_x_synthetic'])
def test_production_target_allowlist(name):
    with pytest.raises(ValueError):
        check_target(name)


def test_explicit_test_target_is_separate():
    check_target('bank_history_synthetic')
    check_target('test_bank_history_a1_synthetic', True)
    with pytest.raises(ValueError):
        check_target('bank_history_synthetic', True)


def test_sql_quoting():
    assert _sql_literal("O'Brien") == "'O''Brien'"


def test_copy_text_cannot_embed_psql_terminator():
    import io
    import pandas as pd
    from importers.postgres_importer import _csv_rows
    for payload in ('prefix\\n\\\\.\\nSELECT 1;', '\\\\.', 'x\\rfoo', 'x\\x00foo'):
        payload = payload.replace('\\n', '\n').replace('\\r', '\r').replace('\\x00', '\x00').replace('\\\\', '\\')
        with pytest.raises(ValueError, match='Unsafe COPY'):
            _csv_rows(io.StringIO(), pd.DataFrame({'value': [payload]}), ['value'])
