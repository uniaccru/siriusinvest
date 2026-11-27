# bank-transfer

Модуль внутрибанковских переводов: легитимность транзакций, защита БД, устойчивость под нагрузкой.
Java 21, Spring Boot 3.5, PostgreSQL 16, Liquibase, Docker.

## Запуск

```bash
cp .env.example .env
docker compose up --build
```

API: `http://localhost:8080`. Профиль `dev` создаёт демо-данные:

| Пользователь | Пароль | HMAC-секрет | Счета |
|---|---|---|---|
| alice | `Passw0rd!` | `alice-dev-hmac-secret` | 40817810000000000001, ...0002 |
| bob | `Passw0rd!` | `bob-dev-hmac-secret` | 40817810000000000003 |
| admin | `Admin123!` | `admin-dev-hmac-secret` | - |

Остаток на каждом клиентском счёте 500 000.00 RUB. Для продакшена: `SPRING_PROFILES_ACTIVE` без `dev`, свои секреты.

## Сценарий

```bash
./scripts/transfer.sh send 40817810000000000001 40817810000000000003 1500.00   # ALLOW -> COMPLETED (201)
./scripts/transfer.sh send 40817810000000000001 40817810000000000003 150000.00 # CHALLENGE -> CHALLENGED
docker compose logs app | grep "MOCK OTP"                                       # код подтверждения
./scripts/transfer.sh confirm <transferId> <otp>                                # -> COMPLETED
./scripts/transfer.sh balance 40817810000000000001
```

Особые суммы: `666.00` - отказ шлюза-заглушки; от 100 000 - подтверждение OTP; от 1 000 000 - отказ.
Проверка журнала (админ): `GET /api/admin/audit/verify`.

## API

| Метод | Путь | Защита |
|---|---|---|
| POST | `/api/auth/login` | rate limit по IP |
| GET | `/api/accounts`, `/api/accounts/{n}`, `/api/accounts/{n}/statement` | JWT, только свои счета |
| POST | `/api/transfers` | JWT + HMAC + `Idempotency-Key` |
| POST | `/api/transfers/{id}/confirm` | JWT + HMAC |
| GET | `/api/transfers/{id}` | JWT, только свои |
| GET | `/api/admin/audit/verify` | JWT, роль ADMIN |

Подпись: `HMAC-SHA256(secret, ts \n nonce \n METHOD \n path \n sha256hex(body))`, заголовки `X-Timestamp`, `X-Nonce`, `X-Signature`.

## Архитектура

Модульный монолит, модули - пакеты `ru.bank.*`. Зависимости направлены в одну сторону:

```
transfer -> account, ledger, risk, audit, gateway
ledger   -> account
risk     -> (ничего; историю получает через порт ActivityProvider, реализованный в transfer)
audit, gateway, account, user - листовые
security -> user, audit
```

| Модуль | Ответственность |
|---|---|
| `transfer` | оркестрация, идемпотентность, конечный автомат, OTP |
| `ledger` | двойная запись, единственное место изменения балансов, лимиты |
| `account` | счета, статусы, блокировки строк |
| `risk` | правила + порт антифрод-модели (`AntifraudClient`): stub / http |
| `audit` | outbox -> журнал с хэш-цепочкой, проверка целостности |
| `gateway` | заглушка платёжного шлюза |
| `security` | JWT, HMAC-подпись запросов, nonce, rate limit |

Поток перевода: `Controller -> Orchestrator`: (1) tx: создать перевод идемпотентно -> (2) вне tx: риск (правила + ML) ->
DENY: REJECTED / CHALLENGE: OTP + `confirm` / ALLOW: шлюз вне tx -> (3) одна tx: блокировка перевода и счетов (по возрастанию id),
проверки, проводки, COMPLETED, событие аудита.

## Что где закрывает

| Мера | Где |
|---|---|
| Аутентификация, авторизация | JWT HS256 (`SecurityConfig`), владение счётом проверяется в `AccountService.requireOwned` |
| Подлинность и целостность запроса, replay | `HmacSignatureFilter`, `NonceStore`, окно по времени |
| Повторная отправка / двойное списание | `Idempotency-Key` + `unique(initiator_id, idempotency_key)`, `unique(transfer_id, direction)` в ledger |
| Гонки и deadlock | `SELECT ... FOR UPDATE` в порядке id, `lock_timeout` 3 c, 409 `RESOURCE_BUSY` |
| Антифрод | `RiskEngine`: правила + score модели, fallback без модели, circuit breaker |
| Подтверждение операции | OTP (HMAC-хэш, TTL, лимит попыток) |
| Защита БД | роли `bank_owner` / `bank_app` / `bank_report`, append-only триггеры, колоночные GRANT, AES-GCM для ФИО и HMAC-секрета, параметризованные запросы (JPA) |
| Неотрицаемость | журнал аудита с хэш-цепочкой, единственный писатель, `/verify` |
| High load | виртуальные потоки, stateless, короткие транзакции, сеть вне tx, outbox вместо блокирующего аудита, индексы под горячие запросы |

## Известные упрощения

- Очередь = таблица outbox в Postgres; в проде заменяется на Kafka/RabbitMQ (интерфейс записи события не меняется).
- Rate limit и nonce: на экземпляр / в Postgres; в проде rate limit на API Gateway, nonce в Redis.
- Номера счетов не шифруются (по ним поиск); для этого нужен blind index.
- Чтение выписок идёт с primary; под нагрузку выносится на read-реплику.
- OTP выводится в лог (`LoggingOtpSender`), шлюз и антифрод-модель - заглушки.
- Секреты берутся из переменных окружения; в проде - Vault / KMS.
- Дневной лимит считается по UTC-суткам.
- Таблица `outbox_event` растёт: нужна задача очистки обработанных записей.

## Подключение ML-сервиса

`app.antifraud.mode=http`, `app.antifraud.url=http://antifraud:8000`. Контракт: `POST /v1/score`,
тело `AntifraudRequest`, ответ `AntifraudResponse{score 0..1, modelVersion}`. Таймаут и circuit breaker настраиваются в `application.yml`.
