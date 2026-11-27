package ru.bank.audit;

import java.time.Instant;
import java.util.UUID;
import ru.bank.common.Crypto;

public final class AuditHasher {
    public static final String GENESIS = "0".repeat(64);

    private AuditHasher() {}

    public static String hash(String prevHash, UUID eventId, Instant occurredAt, String type,
                              String actor, String subject, String payload) {
        String material = String.join("\n",
                prevHash, eventId.toString(), occurredAt.toString(), type, nz(actor), nz(subject), payload);
        return Crypto.sha256Hex(material);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
