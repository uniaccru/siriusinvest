package ru.bank.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Точка записи событий аудита и ИБ. Пишет в outbox в ТОЙ ЖЕ транзакции, что и бизнес-операция:
 * нет бизнес-изменения без события и события без изменения.
 * В журнал с хэш-цепочкой события переносит AuditChainWriter (единственный писатель).
 * НЕ класть в details секреты, OTP, полные номера счетов.
 */
@Service
@RequiredArgsConstructor
public class AuditService {

    private final OutboxEventRepository outbox;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Transactional
    public void record(String type, String actor, String subject, Map<String, Object> details) {
        try {
            String payload = mapper.writeValueAsString(new TreeMap<>(details));
            outbox.save(new OutboxEvent(UUID.randomUUID(), type, actor, subject, payload, Instant.now(clock)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize audit payload", e);
        }
    }
}
