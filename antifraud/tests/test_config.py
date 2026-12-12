from pathlib import Path
import pytest
from config import Settings


def test_configuration_uses_dotenv_without_leaking_password(tmp_path: Path):
    p = tmp_path / '.env'
    p.write_text('DB_NAME=bank_ml_synthetic\nDB_APP_PASSWORD=not-a-real-secret\n')
    settings = Settings.load(env={}, dotenv_path=p)
    assert settings.db_name == 'bank_ml_synthetic'
    assert settings.db_host == 'localhost'
    assert 'not-a-real-secret' not in repr(settings)


@pytest.mark.parametrize('name', ['bank', 'bank_synthetic', '', 'other_synthetic'])
def test_other_databases_are_rejected(name, tmp_path):
    with pytest.raises(ValueError):
        Settings.load(env={'DB_NAME': name, 'DB_APP_PASSWORD': 'placeholder'}, dotenv_path=tmp_path / 'missing')


def test_environment_overrides_file(tmp_path):
    p = tmp_path / '.env'
    p.write_text('DB_NAME=bank_ml_synthetic\nDB_APP_PASSWORD=placeholder\n')
    with pytest.raises(ValueError):
        Settings.load(env={'DB_NAME': 'bank'}, dotenv_path=p)
