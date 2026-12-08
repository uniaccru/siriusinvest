package ru.bank.audit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

final class AuditChainFixture {

    static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private AuditChainFixture() {}

    static final class Entry {
        long id;
        UUID eventId;
        Instant occurredAt;
        String type;
        String actor;
        String subject;
        String payload;
        String prevHash;
        String hash;

        AuditLog toEntity() {
            AuditLog entity = new AuditLog(eventId, occurredAt, type, actor, subject, payload, prevHash, hash);
            ReflectionTestUtils.setField(entity, "id", id);
            return entity;
        }
    }

    static List<Entry> validChain(int size) {
        List<Entry> entries = new ArrayList<>();
        String prevHash = AuditHasher.GENESIS;
        for (int i = 1; i <= size; i++) {
            Entry entry = new Entry();
            entry.id = i;
            entry.eventId = new UUID(0, i);
            entry.occurredAt = START.plusSeconds(i);
            entry.type = AuditEventType.TRANSFER_CREATED;
            entry.actor = "actor-" + i;
            entry.subject = "subject-" + i;
            entry.payload = "{\"n\":" + i + "}";
            entry.prevHash = prevHash;
            entry.hash = AuditHasher.hash(prevHash, entry.eventId, entry.occurredAt, entry.type, entry.actor,
                    entry.subject, entry.payload);
            entries.add(entry);
            prevHash = entry.hash;
        }
        return entries;
    }

    static AuditLogRepository repositoryOf(List<Entry> entries) {
        List<AuditLog> entities = entries.stream().map(Entry::toEntity).toList();
        AuditLogRepository repository = mock(AuditLogRepository.class);
        when(repository.findByIdGreaterThanOrderByIdAsc(anyLong(), any(Pageable.class))).thenAnswer(invocation -> {
            long afterId = invocation.getArgument(0);
            Pageable page = invocation.getArgument(1);
            return entities.stream()
                    .filter(entity -> entity.getId() > afterId)
                    .sorted(Comparator.comparing(AuditLog::getId))
                    .limit(page.getPageSize())
                    .toList();
        });
        return repository;
    }
}
