package ru.bank.transfer;

/**
 * Конечный автомат перевода. Допустимые переходы:
 * CREATED    -> CHALLENGED | COMPLETED | REJECTED | FAILED
 * CHALLENGED -> COMPLETED | FAILED | REJECTED | EXPIRED
 * Остальные статусы терминальные.
 */
public enum TransferStatus {
    CREATED, CHALLENGED, COMPLETED, REJECTED, FAILED, EXPIRED;

    public boolean canTransitionTo(TransferStatus next) {
        return switch (this) {
            case CREATED -> next == CHALLENGED || next == COMPLETED || next == REJECTED || next == FAILED;
            case CHALLENGED -> next == COMPLETED || next == FAILED || next == REJECTED || next == EXPIRED;
            default -> false;
        };
    }

    public boolean isTerminal() {
        return this != CREATED && this != CHALLENGED;
    }
}
