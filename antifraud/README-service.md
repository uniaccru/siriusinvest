# Скоринг переводов с моделью получателя

Сервис использует `catboost_recipient.cbm` с четырьмя числовыми признаками. Java получает историю из PostgreSQL и вызывает `/v2/score` до списания. Поле `completed_at` учитывается только при значении строго раньше времени создания текущего перевода. Идентификаторы счетов нужны для расчёта истории в Java, в запрос модели они не входят.

## Подготовка

Скопируйте модель в `antifraud/models/catboost_recipient.cbm`. Для локального запуска используйте Python 3.12 и `antifraud/requirements-service.txt`. Модель и `.env` должны находиться только локально.

Из корня проекта запустите отдельный сервис.

```powershell
docker compose -f docker-compose.yml -f docker-compose.ml.yml up -d --build antifraud-api-v2
Invoke-RestMethod http://127.0.0.1:8001/ready
$payload = @{amount_numeric=5000; hour=14; day_of_week=0; has_previous_success=0} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://127.0.0.1:8001/v2/score -ContentType 'application/json' -Body $payload
```

Ожидаемый score равен примерно `0.03291617746044298`, версия — `catboost-recipient-v1`. Сборка Java использует корневой Dockerfile, сборка ML — `antifraud/Dockerfile`.

## Подключение Java

Подготовьте локальный `.env` по существующему примеру проекта и убедитесь, что в нём указаны реквизиты вашей учебной банковской БД. PostgreSQL с размеченной историей — отдельная исследовательская база. Перед запуском проверьте, что порт 5432 свободен для банковской базы этого Compose-проекта.

```powershell
docker compose -f docker-compose.yml -f docker-compose.ml.yml up -d --build
docker compose -f docker-compose.yml -f docker-compose.ml.yml logs --tail=50 app antifraud-api-v2
```

Включён режим наблюдения `APP_ANTIFRAUD_OBSERVE_ONLY=true`. В нём реальные оценки CatBoost сохраняются в `ml_score`, значения от `0.01` получают причину `ML_OBSERVE_SUSPICIOUS`, а проведение перевода определяется существующими правилами банка. Журнал `ML_SCORING` содержит ID перевода, score и версию модели. При ошибке вызова ML или вычисления его признаков срабатывают резервные правила `ML_UNAVAILABLE`, а для крупных сумм — дополнительное подтверждение.

Проверьте два перевода между парой счетов без предыстории. После успешного завершения первого второй должен иметь признак `has_previous_success=1`. Для переводов, которые не завершились успешно или завершились после создания текущего, признак остаётся `0`. Даты вычисляются по UTC, сумма передаётся в рублях. Для другой валюты ML-проверка переходит в резервный режим.

100 мс — проектный таймаут HTTP-вызова, а не измеренный бюджет полной операции. В него не входит отдельное получение истории Java из PostgreSQL. До заявления о задержке измерьте весь путь перевода на стенде. При необходимости локального запуска можно задать `APP_ANTIFRAUD_TIMEOUT=500ms` в `.env`, затем пересоздать приложение. Для оценки отказа остановите только `antifraud-api-v2`, выполните новый перевод и проверьте `ML_UNAVAILABLE`.

## Проверки

```powershell
python -m pip install -r antifraud/requirements-test.txt
$env:TEST_RECIPIENT_MODEL = (Resolve-Path antifraud/models/catboost_recipient.cbm).Path
python -m pytest antifraud/tests/test_service.py -q
```

Модель проверена на синтетических данных. Порог 0.01 даёт много ложных тревог, поэтому переход к решениям по модели требует отдельного согласования порогов. В этом наборе изменений HTTP-клиент Java переходит на контракт v2 с четырьмя признаками.
