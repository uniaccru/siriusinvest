package ru.bank.ledger;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    @Query("select coalesce(sum(e.amount), 0) from LedgerEntry e "
            + "where e.accountId = :accountId and e.direction = :direction and e.createdAt >= :since")
    BigDecimal sumSince(@Param("accountId") UUID accountId,
                        @Param("direction") Direction direction,
                        @Param("since") Instant since);

    Page<LedgerEntry> findByAccountIdOrderByIdDesc(UUID accountId, Pageable pageable);
}
