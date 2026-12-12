# SiriusInvest antifraud: initial data access

This module reads the existing synthetic database and assigns reproducible customer profiles. It does not generate or insert transfers.

Python 3.12 environment:

```sh
cd antifraud
source .venv/bin/activate
python --version
python -m pytest -q
python -m src.database
```

The local environment is created in `.venv`; its interpreter is in `.python`. Neither is tracked. Recreate it using a locally installed Python 3.12 with `python3.12 -m venv .venv` and `python -m pip install -r requirements.txt` if needed.

Configuration is read from the repository root `.env` without copying it. Process environment variables override the file. `DB_NAME` must be exactly `bank_ml_synthetic`; it is checked again after connecting, alongside `transaction_read_only`. Defaults: `DB_HOST=localhost`, `DB_PORT=5432`, `DB_APP_USER=bank_app`; `DB_APP_PASSWORD` is required. The current schema grants `bank_report` no SELECT on `users`, so the reader uses the existing app role in read-only transactions. That role itself has write privileges; these guards protect this module, not arbitrary SQL clients. For stronger isolation, arrange a dedicated read-only role with minimum required SELECT grants separately.

`read_customers` returns UUID and creation time, including customers with no accounts; `read_customer_accounts` returns customer account fields. Neither query selects password hashes, HMAC secrets or names. Calls always roll back and close the connection. `generators.profiles.assign_profiles` uses seed 42 by default and assigns one profile per distinct customer UUID, with exact largest-remainder counts; adding or removing customers can change assignments.

## Offline history generator

The generator reads a repeatable-read snapshot and writes local Parquet files; it never inserts banking records. It rejects the snapshot if ledger entries exist at or after the simulated start, because current balances would not be reliable opening balances. Use a snapshot known to contain only the opening funding. Current account statuses and limits are assumed to apply throughout the simulated window; accounts opened after the start or inactive at snapshot time are excluded.

Example small run:

```sh
python -m generators.history_generator --count 1000 --fraud-count 10 --seed 42 \
  --start 2026-09-01T00:00:00Z --end 2026-11-30T00:00:00Z \
  --output-dir data --progress-every 250
```

Defaults are 500000 operations, 1% synthetic fraud, seed 42, and the same period. `--fraud-count` sets an exact count; otherwise `--fraud-rate` is used. Use a fresh output directory: existing output files are not overwritten. The labels and scenario names are isolated in `fraud_labels.parquet`; do not join labels or identifiers into model features. Money is in integer kopecks, and only completed transfers update virtual balances and create paired ledger entries.

The metadata includes a digest of generated tables. Reproducibility requires the same database snapshot, Python/package versions, seed and parameters. The generator currently keeps generated rows in memory; benchmark memory and run time before a full-scale run. Labels are simulated ground truth, not a measure of real-world fraud; a small sample does not establish that no single feature can classify the synthetic labels. Historical bank transfers and the Java antifraud decisions are not used in generating labels.

## History Generator V2

V2 генерирует клиентские попытки и регулярные поступления в общей хронологии с `event_sequence`. Системные поступления не входят в число клиентских операций и не получают fraud-меток. Денежные расчёты и проводки ведутся в копейках. Начальная и конечная сумма по валюте с системным счётом — ноль; системный счёт может иметь отрицательный баланс.

V2 получает снимок из `bank_ml_synthetic` через `docker exec` и локальный `psql` в одной транзакции `REPEATABLE READ READ ONLY`. Подключение не читает `.env` или файл учётных данных. Нужен запущенный контейнер с compose-метками `siriusinvest`/`db`; используются существующие локальные права PostgreSQL. Перед генерацией проверяются фактическая база и режим транзакции, отсутствие проводок с начала периода, ровно один системный счёт и нулевая сумма исходных остатков. Генератор не меняет БД.

После подготовки окружения Python 3.12 и запуска тестов полная генерация выполняется только в **новый пустой каталог**:

```sh
python -m pytest -q
python -m generators.history_generator_v2 \
  --count 500000 --fraud-count 5000 --seed 42 \
  --start 2026-09-01T00:00:00Z --end 2026-11-30T00:00:00Z \
  --output-dir data/another_v2_run --progress-every 25000
```

Существующий `data/full_500k_v2` не перезаписывается. Клиентские события находятся в `transactions.parquet`, отдельные synthetic-метки — в `fraud_labels.parquet`, доходы от системного счёта — в `income_transfers.parquet`. Общий `event_sequence` связывает оба вида событий с парными проводками в `ledger_entries.parquet`. `final_balances.parquet` включает системный и клиентские счета и исходные остатки/лимиты для сверки; `generation_metadata.json` хранит параметры и digest. Не использовать `event_sequence`, ID, метки, результаты обработки и будущие остатки как признаки модели.

Годовые/периодические поступления здесь являются искусственными предположениями, не реальной банковской статистикой. Месячные диапазоны задаются профилями в `IncomeConfig` и опциональным `--income-ranges-json` (целые копейки); вероятности и вариация — параметрами `--income-enrolled-probability`, `--income-monthly-probability`, `--income-day-jitter`, `--income-variation-bps`. Воспроизводимость требует неизменного входного снимка, seed и версий зависимостей. Генерация хранит события в памяти; оцените доступную RAM перед масштабным повтором.

Для независимой сверки и формирования отчётов V2 после генерации см. `audit_v2.py --help`. Импорт в PostgreSQL эта команда не выполняет.

## Импорт V2 в исследовательскую PostgreSQL-копию

`importers.postgres_importer` допускает только `bank_history_synthetic` (отдельный тестовый режим используется исключительно тестами). База должна быть новой проверенной копией `bank_ml_synthetic`, без изменённых исходных счетов и переводов и без существующей схемы `ml`. Проверить текущий источник и контрольные суммы файлов непосредственно перед запуском. Рабочий Java-бэкенд не переключается. Команды для намеренного повторения полного импорта требуют новой пустой копии и отдельного решения пользователя; существующая импортированная база повторно не используется.

Dry-run только читает PostgreSQL, валидирует V2 и создаёт локальную квитанцию с SHA-256 файлов и отпечатком снимка. `--apply` требует эту неизменённую квитанцию и повторяет проверки; staging и банковские записи затем фиксируются одной транзакцией. Создавать квитанцию в приватном каталоге с новым именем:

```sh
python -m importers.postgres_importer --database bank_history_synthetic \
  --dataset data/full_500k_v2 --receipt /absolute/private/path/dry-run.json --dry-run
python -m importers.postgres_importer --database bank_history_synthetic \
  --dataset data/full_500k_v2 --receipt /absolute/private/path/dry-run.json --apply
```

Импортёр использует `docker exec` и существующий локальный PostgreSQL-доступ; `.env` и пароли не читает и не выводит. Факт фиксации хранится в `ml.import_manifest`; клиентские синтетические метки — в `ml.fraud_labels`, без доступа у `bank_app` и `bank_report`. Исторические переводы внесены напрямую для синтетического исследовательского окружения: исторические записи `audit_log` и `outbox_event` не фабриковались.

`ml.fraud_labels.available_at` — момент INSERT в ещё не завершённой транзакции, а не точная метка видимости commit. Для строгого point-in-time используйте только подтверждённую верхнюю границу времени фиксации из отчёта либо более позднее время; до него не считайте метки доступными. Номера PostgreSQL sequence могут иметь пропуски после rollback. При потере связи в момент COMMIT исход неизвестен: сначала проверьте манифест и состояние базы, повтор вслепую запрещён.

Тесты с PostgreSQL создают и затем удаляют только собственные случайные временные базы:

```sh
RUN_POSTGRES_IMPORTER_INTEGRATION=1 python -m pytest -q
```

### DBeaver

Создайте PostgreSQL-подключение к `127.0.0.1`, порту `5432`, базе `bank_history_synthetic`; роль и её существующий пароль вводятся локально в настройках подключения DBeaver. Для просмотра банковских таблиц используйте имеющуюся роль чтения `bank_report`. Она не имеет доступа к `ml.fraud_labels`; просмотр меток допускается только уполномоченной ролью в исследовательском окружении. Не отправляйте полный дамп: копия содержит хеши паролей и зашифрованные чувствительные поля. Перед EDA подготовьте отдельный минимизированный экспорт с point-in-time признаками и проверьте отсутствие секретов и утечки меток.
