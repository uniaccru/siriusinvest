package ru.bank.transfer;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.bank.audit.AuditEventType;
import ru.bank.audit.AuditService;
import ru.bank.common.BusinessRuleException;
import ru.bank.common.Masks;
import ru.bank.common.NotFoundException;
import ru.bank.ledger.LedgerService;
import ru.bank.risk.RiskResult;

/**
 * Атомарное исполнение перевода: блокировка перевода -> блокировка счетов -> проводки -> COMPLETED -> событие аудита.
 * Всё в одной транзакции. При BusinessRuleException транзакция откатывается целиком,
 * а статус FAILED выставляет оркестратор отдельной транзакцией.
 * Порядок блокировок всегда: transfer, затем accounts по возрастанию id.
 */
@Service
@RequiredArgsConstructor
public class TransferExecutor {

    private final TransferRepository repo;
    private final LedgerService ledger;
    private final AuditService audit;
    private final Clock clock;

    @Transactional
    public Transfer execute(UUID transferId, RiskResult risk) {
        Transfer t = repo.lockById(transferId)
                .orElseThrow(() -> new NotFoundException("TRANSFER_NOT_FOUND", "Transfer not found"));
        if (t.getStatus() == TransferStatus.COMPLETED) {
            return t; // уже проведён (повтор / конкурентный запрос)
        }
        if (t.getStatus() != TransferStatus.CREATED && t.getStatus() != TransferStatus.CHALLENGED) {
            throw new BusinessRuleException("TRANSFER_NOT_EXECUTABLE", "Transfer is in status " + t.getStatus());
        }
        t.applyRisk(risk);
        ledger.post(t.getId(), t.getFromAccountId(), t.getToAccountId(), t.getAmount(), t.getCurrency());
        t.complete(Instant.now(clock));
        audit.record(AuditEventType.TRANSFER_COMPLETED, t.getInitiatorId().toString(), t.getId().toString(), Map.of(
                "from", Masks.account(t.getFromAccountNumber()),
                "to", Masks.account(t.getToAccountNumber()),
                "amount", t.getAmount().toPlainString(),
                "currency", t.getCurrency()));
        return t;
    }
}
