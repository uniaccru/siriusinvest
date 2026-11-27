package ru.bank.audit;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuditVerifier {

    public record Result(boolean valid, long checked, Long firstBrokenId) {}

    private final AuditLogRepository auditLog;

    /** Пересчитывает всю хэш-цепочку. Любая правка записи в обход приложения ломает цепочку. */
    @Transactional(readOnly = true)
    public Result verify() {
        String prev = AuditHasher.GENESIS;
        long lastId = 0;
        long checked = 0;
        while (true) {
            List<AuditLog> page = auditLog.findByIdGreaterThanOrderByIdAsc(lastId, PageRequest.of(0, 1000));
            if (page.isEmpty()) {
                return new Result(true, checked, null);
            }
            for (AuditLog e : page) {
                String expected = AuditHasher.hash(prev, e.getEventId(), e.getOccurredAt(), e.getEventType(),
                        e.getActor(), e.getSubject(), e.getPayload());
                if (!e.getPrevHash().equals(prev) || !e.getHash().equals(expected)) {
                    return new Result(false, checked, e.getId());
                }
                prev = e.getHash();
                lastId = e.getId();
                checked++;
            }
        }
    }
}
