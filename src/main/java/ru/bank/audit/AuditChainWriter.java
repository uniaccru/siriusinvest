package ru.bank.audit;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.bank.config.AppProperties;

/**
 * Переносит события из outbox в audit_log и строит хэш-цепочку.
 * Цепочка требует строгой последовательности, поэтому писатель один: между экземплярами приложения
 * выбирается через pg_try_advisory_xact_lock. Горячий путь запроса при этом не сериализуется.
 */
@Slf4j
@Component
public class AuditChainWriter {

    private static final long LOCK_KEY = 7_270_001L;

    private final OutboxEventRepository outbox;
    private final AuditLogRepository auditLog;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final int batchSize;

    public AuditChainWriter(OutboxEventRepository outbox, AuditLogRepository auditLog, JdbcTemplate jdbc,
                            PlatformTransactionManager txManager, Clock clock, AppProperties props) {
        this.outbox = outbox;
        this.auditLog = auditLog;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
        this.batchSize = props.audit().batchSize();
    }

    @Scheduled(fixedDelayString = "${app.audit.poll-ms:500}")
    public void drain() {
        try {
            Integer processed;
            do {
                processed = tx.execute(status -> drainBatch());
            } while (processed != null && processed > 0);
        } catch (Exception e) {
            log.error("Audit chain writer failed, will retry", e);
        }
    }

    private int drainBatch() {
        Boolean locked = jdbc.queryForObject("select pg_try_advisory_xact_lock(?)", Boolean.class, LOCK_KEY);
        if (!Boolean.TRUE.equals(locked)) {
            return 0; // другой экземпляр сейчас пишет цепочку
        }
        List<OutboxEvent> batch = outbox.findByProcessedFalseOrderByIdAsc(PageRequest.of(0, batchSize));
        if (batch.isEmpty()) {
            return 0;
        }
        String prev = auditLog.findTopByOrderByIdDesc().map(AuditLog::getHash).orElse(AuditHasher.GENESIS);
        Instant now = Instant.now(clock);
        for (OutboxEvent e : batch) {
            String hash = AuditHasher.hash(prev, e.getEventId(), e.getOccurredAt(), e.getEventType(),
                    e.getActor(), e.getSubject(), e.getPayload());
            auditLog.save(new AuditLog(e.getEventId(), e.getOccurredAt(), e.getEventType(), e.getActor(),
                    e.getSubject(), e.getPayload(), prev, hash));
            e.markProcessed(now);
            prev = hash;
        }
        return batch.size();
    }
}
