package ru.bank.transfer;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import ru.bank.risk.ActivityProvider;

/** Реализация порта risk.ActivityProvider поверх таблицы transfers. */
@Component
@RequiredArgsConstructor
public class TransferActivityProvider implements ActivityProvider {

    private static final List<TransferStatus> NOT_COUNTED = List.of(TransferStatus.REJECTED, TransferStatus.FAILED);

    private final TransferRepository transfers;

    @Override
    @Transactional(readOnly = true)
    public long recentOutgoingCount(UUID fromAccountId, Instant since, UUID excludedTransferId) {
        return transfers.countRecent(fromAccountId, since, excludedTransferId, NOT_COUNTED);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isKnownPayee(UUID initiatorId, UUID toAccountId) {
        return transfers.existsByInitiatorIdAndToAccountIdAndStatus(initiatorId, toAccountId, TransferStatus.COMPLETED);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean hasPreviousSuccess(UUID fromAccountId, UUID toAccountId, Instant createdAt) {
        return transfers.existsByFromAccountIdAndToAccountIdAndStatusAndCompletedAtBefore(
                fromAccountId, toAccountId, TransferStatus.COMPLETED, createdAt);
    }
}
