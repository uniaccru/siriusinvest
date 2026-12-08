package ru.bank.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class AuditHasherTest {

    private static final String PREV_HASH = AuditHasher.GENESIS;
    private static final UUID EVENT_ID = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
    private static final Instant OCCURRED_AT = Instant.parse("2026-01-01T12:00:00Z");
    private static final String TYPE = AuditEventType.TRANSFER_CREATED;
    private static final String ACTOR = "user-1";
    private static final String SUBJECT = "transfer-1";
    private static final String PAYLOAD = "{\"amount\":\"100.00\"}";
    private static final String GOLDEN_HASH = "513fc28744e2c466d027b102043dc952254c6739b73b3cfeffc6e5697068508b";
    private static final String GOLDEN_HASH_WITHOUT_ACTOR_AND_SUBJECT = "faae33a93b35172abbd9979cba406ee7301898062d97be865dd7b396fb6f047f";

    private static String baseHash() {
        return AuditHasher.hash(PREV_HASH, EVENT_ID, OCCURRED_AT, TYPE, ACTOR, SUBJECT, PAYLOAD);
    }

    static Stream<Arguments> changedInputs() {
        return Stream.of(
                Arguments.of("prevHash", AuditHasher.hash("1".repeat(64), EVENT_ID, OCCURRED_AT, TYPE, ACTOR, SUBJECT, PAYLOAD)),
                Arguments.of("eventId", AuditHasher.hash(PREV_HASH, UUID.randomUUID(), OCCURRED_AT, TYPE, ACTOR, SUBJECT, PAYLOAD)),
                Arguments.of("occurredAt", AuditHasher.hash(PREV_HASH, EVENT_ID, OCCURRED_AT.plusSeconds(1), TYPE, ACTOR, SUBJECT, PAYLOAD)),
                Arguments.of("type", AuditHasher.hash(PREV_HASH, EVENT_ID, OCCURRED_AT, AuditEventType.TRANSFER_FAILED, ACTOR, SUBJECT, PAYLOAD)),
                Arguments.of("actor", AuditHasher.hash(PREV_HASH, EVENT_ID, OCCURRED_AT, TYPE, "user-2", SUBJECT, PAYLOAD)),
                Arguments.of("subject", AuditHasher.hash(PREV_HASH, EVENT_ID, OCCURRED_AT, TYPE, ACTOR, "transfer-2", PAYLOAD)),
                Arguments.of("payload", AuditHasher.hash(PREV_HASH, EVENT_ID, OCCURRED_AT, TYPE, ACTOR, SUBJECT, "{\"amount\":\"100.01\"}")));
    }

    @Test
    void genesisHashIsSixtyFourZeros() {
        assertThat(AuditHasher.GENESIS).isEqualTo("0".repeat(64));
    }

    @Test
    void hashMatchesIndependentlyComputedSha256OfCanonicalForm() {
        assertThat(baseHash()).isEqualTo(GOLDEN_HASH);
    }

    @Test
    void missingActorAndSubjectAreHashedAsEmptyStrings() {
        String hash = AuditHasher.hash(PREV_HASH, EVENT_ID, OCCURRED_AT, TYPE, null, null, "{}");

        assertThat(hash).isEqualTo(GOLDEN_HASH_WITHOUT_ACTOR_AND_SUBJECT);
    }

    @Test
    void hashIsDeterministic() {
        assertThat(baseHash()).isEqualTo(baseHash());
    }

    @Test
    void hashIsLowercaseHexOfFixedLength() {
        assertThat(baseHash()).matches("[0-9a-f]{64}");
    }

    @ParameterizedTest(name = "changing {0}")
    @MethodSource("changedInputs")
    void changingAnyInputChangesTheHash(String field, String changedHash) {
        assertThat(changedHash).isNotEqualTo(baseHash());
    }
}
