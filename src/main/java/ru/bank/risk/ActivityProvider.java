package ru.bank.risk;

import java.time.Instant;
import java.util.UUID;

/**
 * Порт: откуда риск-движок берёт историю операций. Реализуется в модуле transfer
 * (инверсия зависимости: risk не знает о transfer).
 */
public interface ActivityProvider {

    /** Сколько исходящих переводов со счёта было с момента since (кроме текущего). */
    long recentOutgoingCount(UUID fromAccountId, Instant since, UUID excludedTransferId);

    /** Был ли у инициатора успешный перевод на этот счёт раньше. */
    boolean isKnownPayee(UUID initiatorId, UUID toAccountId);

    /** A completed transfer between this pair, strictly before the current creation time. */
    boolean hasPreviousSuccess(UUID fromAccountId, UUID toAccountId, Instant createdAt);
}
