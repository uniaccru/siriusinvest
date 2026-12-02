import os
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from antifraud.app_v2 import create_app


EXAMPLE = dict(amount_numeric=5000, hour=14, day_of_week=0, has_previous_success=0)


@pytest.fixture
def client():
    path = os.environ.get('TEST_RECIPIENT_MODEL')
    if not path:
        pytest.skip('Set TEST_RECIPIENT_MODEL to the recipient model file')
    with TestClient(create_app(Path(path))) as client:
        yield client


def test_control_prediction_and_readiness(client):
    response = client.post('/v2/score', json=EXAMPLE)
    assert response.status_code == 200
    assert response.json()['score'] == pytest.approx(0.03291617746044298, abs=1e-10)
    assert response.json()['modelVersion'] == 'catboost-recipient-v1'
    assert client.get('/ready').status_code == 200
    assert 'antifraud_v2_score_requests_total' in client.get('/metrics', follow_redirects=True).text


@pytest.mark.parametrize('field,value', [
    ('amount_numeric', -1), ('amount_numeric', 0), ('amount_numeric', '5000'),
    ('hour', -1), ('hour', 24), ('hour', 14.5), ('hour', True),
    ('day_of_week', 7), ('has_previous_success', 2), ('has_previous_success', True),
    ('unknown_field', 1),
])
def test_invalid_features_are_rejected(client, field, value):
    assert client.post('/v2/score', json={**EXAMPLE, field: value}).status_code == 422


def test_missing_model_prevents_startup(tmp_path):
    with pytest.raises(Exception):
        with TestClient(create_app(tmp_path / 'missing.cbm')):
            pass
