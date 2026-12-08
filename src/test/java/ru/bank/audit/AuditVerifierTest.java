package ru.bank.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import ru.bank.audit.AuditChainFixture.Entry;

class AuditVerifierTest {

    private static final int PAGE_SIZE = 1000;
    private static final int CHAIN_SIZE = 5;

    private AuditVerifier verifierFor(List<Entry> entries) {
        return new AuditVerifier(AuditChainFixture.repositoryOf(entries));
    }

    static Stream<Arguments> contentChanges() {
        return Stream.of(
                change("payload", entry -> entry.payload = "{\"n\":999}"),
                change("actor", entry -> entry.actor = "intruder"),
                change("subject", entry -> entry.subject = "other-subject"),
                change("type", entry -> entry.type = AuditEventType.TRANSFER_FAILED),
                change("occurredAt", entry -> entry.occurredAt = entry.occurredAt.plusSeconds(1)),
                change("eventId", entry -> entry.eventId = UUID.randomUUID()),
                change("hash", entry -> entry.hash = "f".repeat(64)));
    }

    private static Arguments change(String field, Consumer<Entry> mutation) {
        return Arguments.of(field, mutation);
    }

    @Test
    void emptyChainIsValid() {
        AuditVerifier.Result result = verifierFor(List.of()).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(true, 0, null));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 10, 999, 1000, 1001, 2500})
    void untouchedChainIsValidAndFullyChecked(int size) {
        AuditVerifier.Result result = verifierFor(AuditChainFixture.validChain(size)).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(true, size, null));
    }

    @ParameterizedTest(name = "changed {0}")
    @MethodSource("contentChanges")
    void changedEntryContentIsDetectedAtThatEntry(String field, Consumer<Entry> mutation) {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        Entry target = entries.get(2);
        mutation.accept(target);

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, 2, target.id));
    }

    @Test
    void changeInTheFirstEntryIsDetected() {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        entries.get(0).payload = "{\"n\":999}";

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, 0, 1L));
    }

    @Test
    void changeInTheLastEntryIsDetected() {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        entries.get(CHAIN_SIZE - 1).payload = "{\"n\":999}";

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, CHAIN_SIZE - 1, (long) CHAIN_SIZE));
    }

    @Test
    void removedEntryIsDetectedAtTheFollowingEntry() {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        Entry following = entries.get(3);
        entries.remove(2);

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, 2, following.id));
    }

    @Test
    void removedFirstEntryIsDetectedAtTheNewFirstEntry() {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        Entry newFirst = entries.get(1);
        entries.remove(0);

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, 0, newFirst.id));
    }

    @Test
    void brokenLinkToPreviousEntryIsDetectedEvenWhenHashIsConsistentWithContent() {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        Entry target = entries.get(2);
        target.prevHash = "a".repeat(64);
        target.hash = AuditHasher.hash(target.prevHash, target.eventId, target.occurredAt, target.type, target.actor,
                target.subject, target.payload);

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, 2, target.id));
    }

    @Test
    void firstEntryNotLinkedToGenesisIsDetected() {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        entries.get(0).prevHash = "b".repeat(64);

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, 0, 1L));
    }

    @Test
    void onlyTheFirstBrokenEntryIsReported() {
        List<Entry> entries = AuditChainFixture.validChain(CHAIN_SIZE);
        entries.get(1).payload = "{\"n\":999}";
        entries.get(3).payload = "{\"n\":888}";

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, 1, entries.get(1).id));
    }

    @Test
    void changeBeyondTheFirstPageIsDetected() {
        List<Entry> entries = AuditChainFixture.validChain(2 * PAGE_SIZE + 500);
        Entry target = entries.get(PAGE_SIZE + 499);
        target.payload = "{\"n\":999}";

        AuditVerifier.Result result = verifierFor(entries).verify();

        assertThat(result).isEqualTo(new AuditVerifier.Result(false, PAGE_SIZE + 499, target.id));
    }

    @Test
    void chainIsReadInPagesOfOneThousandEntries() {
        AuditLogRepository repository = AuditChainFixture.repositoryOf(AuditChainFixture.validChain(2 * PAGE_SIZE + 500));
        ArgumentCaptor<Pageable> pages = ArgumentCaptor.forClass(Pageable.class);

        new AuditVerifier(repository).verify();

        verify(repository, times(4)).findByIdGreaterThanOrderByIdAsc(anyLong(), pages.capture());
        assertThat(pages.getAllValues()).allSatisfy(page -> assertThat(page.getPageSize()).isEqualTo(PAGE_SIZE));
    }
}
