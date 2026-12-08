package ru.bank.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Historical posting is available only in the synthetic profile. */
@Service
@Profile("synthetic & !dev")
public class SyntheticLedgerService {
    private final LedgerService ledger;
    public SyntheticLedgerService(LedgerService ledger) { this.ledger = ledger; }

    @Transactional(propagation = Propagation.MANDATORY)
    public void post(UUID transferId, UUID fromId, UUID toId, BigDecimal amount, String currency, Instant at) {
        ledger.postAt(transferId, fromId, toId, amount, currency, at);
    }
}
