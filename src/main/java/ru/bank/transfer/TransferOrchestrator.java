package ru.bank.transfer;

import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import ru.bank.account.Account;
import ru.bank.account.AccountService;
import ru.bank.common.ApiException;
import ru.bank.common.BusinessRuleException;
import ru.bank.common.NotFoundException;
import ru.bank.gateway.GatewayResult;
import ru.bank.gateway.PaymentGateway;
import ru.bank.risk.RiskEngine;
import ru.bank.risk.RiskRequest;
import ru.bank.risk.RiskResult;

/**
 * Прикладной сервис переводов. НЕ транзакционный: оркестрирует короткие транзакции и внешние вызовы.
 *
 *  1. [tx] создать перевод (идемпотентно)              TransferRegistry.createOrGet
 *  2.      оценить риск (правила + ML)                 RiskEngine          - вне транзакции БД
 *  3a.     DENY       -> [tx] REJECTED
 *  3b.     CHALLENGE  -> [tx] CHALLENGED + OTP; дальше POST /confirm
 *  3c.     ALLOW      -> шлюз (заглушка), затем [tx] исполнение (блокировки + проводки)
 *
 * Сетевые вызовы (ML, шлюз) никогда не выполняются под блокировками строк и без удержания транзакции.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TransferOrchestrator {

    private final AccountService accounts;
    private final TransferRegistry registry;
    private final TransferExecutor executor;
    private final RiskEngine riskEngine;
    private final PaymentGateway gateway;
    private final OtpSender otpSender;
    private final TransferRepository transfers;
    private final Clock clock;

    public TransferResult create(UUID userId, String idempotencyKey, CreateTransferRequest req) {
        Account from = accounts.requireOwned(req.fromAccount(), userId);
        Account to = accounts.getByNumber(req.toAccount());
        if (from.getId().equals(to.getId())) {
            throw new BusinessRuleException("SAME_ACCOUNT", "Source and destination accounts must differ");
        }
        String currency = req.currency() != null ? req.currency() : from.getCurrency();
        if (!from.getCurrency().equals(currency) || !to.getCurrency().equals(currency)) {
            throw new BusinessRuleException("CURRENCY_MISMATCH", "Currency mismatch");
        }
        if (!from.isActive() || !to.isActive()) {
            throw new BusinessRuleException("ACCOUNT_NOT_ACTIVE", "Account is not active");
        }

        CreateTransferCommand cmd = new CreateTransferCommand(
                userId, idempotencyKey, from, to, req.amount().setScale(2, RoundingMode.UNNECESSARY), currency);

        TransferRegistry.Created created;
        try {
            created = registry.createOrGet(cmd);
        } catch (DataIntegrityViolationException race) {
            // два одинаковых запроса одновременно: проиграли на unique(initiator_id, idempotency_key)
            created = new TransferRegistry.Created(registry.getExisting(cmd), false);
        }

        Transfer t = created.transfer();
        if (t.getStatus() == TransferStatus.CREATED) {
            t = process(t); // новый перевод или добивание незавершённого при повторе
        }
        return new TransferResult(TransferView.from(t), created.isNew());
    }

    public TransferView confirm(UUID userId, UUID transferId, String code) {
        OtpCheck check = registry.verifyOtp(transferId, userId, code);
        switch (check) {
            case WRONG -> throw new BusinessRuleException("OTP_INVALID", "Invalid confirmation code");
            case EXPIRED -> throw new BusinessRuleException("OTP_EXPIRED", "Confirmation code expired");
            case LOCKED -> throw new BusinessRuleException("OTP_ATTEMPTS_EXCEEDED", "Too many attempts, transfer rejected");
            case NOT_CONFIRMABLE -> throw new ApiException(HttpStatus.CONFLICT, "TRANSFER_NOT_CONFIRMABLE",
                    "Transfer is not awaiting confirmation");
            case OK -> { }
        }
        Transfer t = transfers.findByIdAndInitiatorId(transferId, userId)
                .orElseThrow(() -> new NotFoundException("TRANSFER_NOT_FOUND", "Transfer not found"));
        if (t.getStatus() == TransferStatus.COMPLETED) {
            return TransferView.from(t);
        }
        return TransferView.from(settle(t, null));
    }

    public TransferView get(UUID userId, UUID transferId) {
        return transfers.findByIdAndInitiatorId(transferId, userId)
                .map(TransferView::from)
                .orElseThrow(() -> new NotFoundException("TRANSFER_NOT_FOUND", "Transfer not found"));
    }

    private Transfer process(Transfer t) {
        RiskResult risk = riskEngine.evaluate(new RiskRequest(t.getId(), t.getInitiatorId(), t.getFromAccountId(),
                t.getToAccountId(), t.getAmount(), t.getCurrency(), Instant.now(clock)));
        switch (risk.decision()) {
            case DENY:
                return registry.reject(t.getId(), risk);
            case CHALLENGE:
                TransferRegistry.ChallengeResult c = registry.challenge(t.getId(), risk);
                if (c.otpCode() != null) {
                    otpSender.send(c.transfer(), c.otpCode()); // после коммита транзакции
                }
                return c.transfer();
            default:
                return settle(t, risk);
        }
    }

    /** Шлюз (вне транзакции), затем атомарное исполнение. */
    private Transfer settle(Transfer t, RiskResult risk) {
        GatewayResult g = gateway.authorize(t.getId(), t.getAmount(), t.getCurrency());
        if (!g.approved()) {
            return registry.fail(t.getId(), "GATEWAY_DECLINED", risk);
        }
        try {
            return executor.execute(t.getId(), risk);
        } catch (BusinessRuleException e) {
            return registry.fail(t.getId(), e.getCode(), risk);
        }
    }
}
