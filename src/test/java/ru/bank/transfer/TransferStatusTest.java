package ru.bank.transfer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TransferStatusTest {

    @Test
    void createdCanMoveToAllNonExpiredStates() {
        assertTrue(TransferStatus.CREATED.canTransitionTo(TransferStatus.CHALLENGED));
        assertTrue(TransferStatus.CREATED.canTransitionTo(TransferStatus.COMPLETED));
        assertTrue(TransferStatus.CREATED.canTransitionTo(TransferStatus.REJECTED));
        assertTrue(TransferStatus.CREATED.canTransitionTo(TransferStatus.FAILED));
        assertFalse(TransferStatus.CREATED.canTransitionTo(TransferStatus.EXPIRED));
    }

    @Test
    void challengedCanBeConfirmedRejectedOrExpired() {
        assertTrue(TransferStatus.CHALLENGED.canTransitionTo(TransferStatus.COMPLETED));
        assertTrue(TransferStatus.CHALLENGED.canTransitionTo(TransferStatus.EXPIRED));
        assertFalse(TransferStatus.CHALLENGED.canTransitionTo(TransferStatus.CREATED));
    }

    @Test
    void terminalStatesAreFinal() {
        for (TransferStatus s : new TransferStatus[] {TransferStatus.COMPLETED, TransferStatus.REJECTED,
                TransferStatus.FAILED, TransferStatus.EXPIRED}) {
            assertTrue(s.isTerminal());
            for (TransferStatus next : TransferStatus.values()) {
                assertFalse(s.canTransitionTo(next), s + " -> " + next);
            }
        }
    }
}
