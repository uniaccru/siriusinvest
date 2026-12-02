package ru.bank.transfer;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TransferRepository extends JpaRepository<Transfer, UUID> {

    Optional<Transfer> findByInitiatorIdAndIdempotencyKey(UUID initiatorId, String idempotencyKey);

    Optional<Transfer> findByIdAndInitiatorId(UUID id, UUID initiatorId);

    /** SELECT ... FOR UPDATE: сериализует конкурентные операции над одним переводом. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Transfer t where t.id = :id")
    Optional<Transfer> lockById(@Param("id") UUID id);

    @Query("select count(t) from Transfer t where t.fromAccountId = :accountId and t.createdAt >= :since "
            + "and t.id <> :excludedId and t.status not in :excludedStatuses")
    long countRecent(@Param("accountId") UUID accountId,
                     @Param("since") Instant since,
                     @Param("excludedId") UUID excludedId,
                     @Param("excludedStatuses") Collection<TransferStatus> excludedStatuses);

    boolean existsByInitiatorIdAndToAccountIdAndStatus(UUID initiatorId, UUID toAccountId, TransferStatus status);

    boolean existsByFromAccountIdAndToAccountIdAndStatusAndCompletedAtBefore(
            UUID fromAccountId, UUID toAccountId, TransferStatus status, Instant createdAt);
}
