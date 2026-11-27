package ru.bank.transfer;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.bank.audit.AuditEventType;
import ru.bank.audit.AuditService;
import ru.bank.common.ApiException;
import ru.bank.common.Masks;
import ru.bank.common.NotFoundException;
import ru.bank.config.AppProperties;
import ru.bank.risk.RiskResult;
import org.springframework.http.HttpStatus;

/**
 * Короткие транзакции над агрегатом Transfer (создание, смена статуса, OTP).
 * Каждый метод блокирует строку перевода и проверяет текущий статус, поэтому повторные и конкурентные
 * вызовы безопасны (идемпотентны). Риск-оценка и вызовы шлюза выполняются ВНЕ этих транзакций.
 */
@Service
@RequiredArgsConstructor
public class TransferRegistry {

    public record Created(Transfer transfer, boolean isNew) {}

    public record ChallengeResult(Transfer transfer, String otpCode) {}

    private final TransferRepository repo;
    private final AuditService audit;
    private final OtpService otp;
    private final Clock clock;
    private final AppProperties props;

    @Transactional
    public Created createOrGet(CreateTransferCommand cmd) {
        Optional<Transfer> existing = repo.findByInitiatorIdAndIdempotencyKey(cmd.userId(), cmd.idempotencyKey());
        if (existing.isPresent()) {
            return new Created(requireSameRequest(existing.get(), cmd), false);
        }
        Transfer t = repo.saveAndFlush(Transfer.create(cmd.idempotencyKey(), requestHash(cmd), cmd.userId(),
                cmd.from(), cmd.to(), cmd.amount(), cmd.currency(), Instant.now(clock)));
        audit.record(AuditEventType.TRANSFER_CREATED, cmd.userId().toString(), t.getId().toString(), Map.of(
                "from", Masks.account(cmd.from().getNumber()),
                "to", Masks.account(cmd.to().getNumber()),
                "amount", cmd.amount().toPlainString(),
                "currency", cmd.currency()));
        return new Created(t, true);
    }

    /** Используется после гонки на unique(initiator_id, idempotency_key). */
    @Transactional(readOnly = true)
    public Transfer getExisting(CreateTransferCommand cmd) {
        Transfer t = repo.findByInitiatorIdAndIdempotencyKey(cmd.userId(), cmd.idempotencyKey())
                .orElseThrow(() -> new IllegalStateException("Idempotent transfer vanished"));
        return requireSameRequest(t, cmd);
    }

    @Transactional
    public Transfer reject(UUID id, RiskResult risk) {
        Transfer t = lock(id);
        if (t.getStatus() != TransferStatus.CREATED) {
            return t;
        }
        t.applyRisk(risk);
        t.reject("RISK_DENIED", Instant.now(clock));
        audit.record(AuditEventType.TRANSFER_REJECTED, t.getInitiatorId().toString(), t.getId().toString(),
                Map.of("reasons", risk.reasons()));
        return t;
    }

    @Transactional
    public ChallengeResult challenge(UUID id, RiskResult risk) {
        Transfer t = lock(id);
        if (t.getStatus() != TransferStatus.CREATED) {
            return new ChallengeResult(t, null);
        }
        Instant now = Instant.now(clock);
        String code = otp.generate();
        t.applyRisk(risk);
        t.challenge(otp.hash(t.getId(), code), now.plus(props.otp().ttl()), now);
        audit.record(AuditEventType.TRANSFER_CHALLENGED, t.getInitiatorId().toString(), t.getId().toString(),
                Map.of("reasons", risk.reasons()));
        return new ChallengeResult(t, code);
    }

    @Transactional
    public Transfer fail(UUID id, String reason, RiskResult risk) {
        Transfer t = lock(id);
        if (t.getStatus().isTerminal()) {
            return t;
        }
        t.applyRisk(risk);
        t.fail(reason, Instant.now(clock));
        audit.record(AuditEventType.TRANSFER_FAILED, t.getInitiatorId().toString(), t.getId().toString(),
                Map.of("reason", reason));
        return t;
    }

    /**
     * Проверка OTP. Результат возвращается значением, а не исключением, чтобы счётчик попыток
     * и смена статуса закоммитились, а не откатились.
     */
    @Transactional
    public OtpCheck verifyOtp(UUID id, UUID userId, String code) {
        Transfer t = repo.lockById(id)
                .filter(x -> x.getInitiatorId().equals(userId))
                .orElseThrow(() -> new NotFoundException("TRANSFER_NOT_FOUND", "Transfer not found"));
        if (t.getStatus() == TransferStatus.COMPLETED) {
            return OtpCheck.OK; // идемпотентный повтор подтверждения
        }
        if (t.getStatus() != TransferStatus.CHALLENGED) {
            return OtpCheck.NOT_CONFIRMABLE;
        }
        Instant now = Instant.now(clock);
        String actor = userId.toString();
        String subject = t.getId().toString();
        if (now.isAfter(t.getOtpExpiresAt())) {
            t.expire(now);
            audit.record(AuditEventType.TRANSFER_EXPIRED, actor, subject, Map.of());
            return OtpCheck.EXPIRED;
        }
        if (otp.matches(t.getId(), code, t.getOtpHash())) {
            audit.record(AuditEventType.OTP_CONFIRMED, actor, subject, Map.of());
            return OtpCheck.OK;
        }
        int attempts = t.registerOtpAttempt();
        if (attempts >= props.otp().maxAttempts()) {
            t.reject("OTP_ATTEMPTS_EXCEEDED", now);
            audit.record(AuditEventType.OTP_FAILED, actor, subject, Map.of("attempts", attempts, "locked", true));
            return OtpCheck.LOCKED;
        }
        audit.record(AuditEventType.OTP_FAILED, actor, subject, Map.of("attempts", attempts, "locked", false));
        return OtpCheck.WRONG;
    }

    private Transfer lock(UUID id) {
        return repo.lockById(id).orElseThrow(() -> new NotFoundException("TRANSFER_NOT_FOUND", "Transfer not found"));
    }

    private static String requestHash(CreateTransferCommand cmd) {
        return ru.bank.common.Crypto.sha256Hex(String.join("|",
                cmd.from().getNumber(), cmd.to().getNumber(), cmd.amount().toPlainString(), cmd.currency()));
    }

    /** Тот же Idempotency-Key с другим телом запроса - ошибка клиента, а не повтор. */
    private static Transfer requireSameRequest(Transfer existing, CreateTransferCommand cmd) {
        if (!existing.getRequestHash().equals(requestHash(cmd))) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request");
        }
        return existing;
    }
}
