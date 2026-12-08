package ru.bank.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import ru.bank.account.Account;
import ru.bank.transfer.CreateTransferRequest;
import ru.bank.transfer.TransferOrchestrator;
import ru.bank.transfer.TransferResult;
import ru.bank.transfer.TransferStatus;
import ru.bank.user.User;

class ConcurrentTransfersIT extends PostgresIntegrationSupport {

    private static final BigDecimal HUNDRED = new BigDecimal("100.00");

    @Autowired
    private TransferOrchestrator orchestrator;

    private static <T> List<T> runConcurrently(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch ready = new CountDownLatch(tasks.size());
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return task.call();
                }));
            }
            ready.await();
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private Callable<TransferResult> transfer(User initiator, String key, Account from, Account to, BigDecimal amount) {
        return () -> orchestrator.create(initiator.getId(), key,
                new CreateTransferRequest(from.getNumber(), to.getNumber(), amount, null));
    }

    private long ledgerEntries(Account account) {
        return jdbc.queryForObject("select count(*) from ledger_entries where account_id = ?", Long.class, account.getId());
    }

    @Test
    void parallelTransfersNeverOverdrawTheSourceAccount() throws Exception {
        User owner = createUser();
        Account from = createAccount(owner, "500.00");
        Account to = createAccount(createUser(), "0.00");
        List<Callable<TransferResult>> tasks = IntStream.range(0, 20)
                .mapToObj(i -> transfer(owner, "key-" + i + "-" + UUID.randomUUID(), from, to, HUNDRED))
                .toList();

        List<TransferResult> results = runConcurrently(tasks);

        Map<TransferStatus, Long> byStatus = results.stream()
                .collect(Collectors.groupingBy(result -> result.view().status(), Collectors.counting()));
        assertThat(byStatus).containsOnlyKeys(TransferStatus.COMPLETED, TransferStatus.FAILED)
                .containsEntry(TransferStatus.COMPLETED, 5L)
                .containsEntry(TransferStatus.FAILED, 15L);
        assertThat(results).filteredOn(result -> result.view().status() == TransferStatus.FAILED)
                .allSatisfy(result -> assertThat(result.view().failureReason()).isEqualTo("INSUFFICIENT_FUNDS"));
        assertThat(balanceOf(from)).isEqualByComparingTo("0.00");
        assertThat(balanceOf(to)).isEqualByComparingTo("500.00");
        assertThat(ledgerEntries(from)).isEqualTo(5);
        assertThat(ledgerEntries(to)).isEqualTo(5);
    }

    @Test
    void parallelRequestsWithTheSameIdempotencyKeyCreateAndPostOneTransfer() throws Exception {
        User owner = createUser();
        Account from = createAccount(owner, "1000.00");
        Account to = createAccount(createUser(), "0.00");
        String key = "same-key-" + UUID.randomUUID();
        List<Callable<TransferResult>> tasks = IntStream.range(0, 10)
                .mapToObj(i -> transfer(owner, key, from, to, HUNDRED))
                .toList();

        List<TransferResult> results = runConcurrently(tasks);

        assertThat(results).filteredOn(TransferResult::created).hasSize(1);
        assertThat(results).extracting(result -> result.view().id()).containsOnly(results.get(0).view().id());
        assertThat(results).extracting(result -> result.view().status()).containsOnly(TransferStatus.COMPLETED);
        Long storedTransfers = jdbc.queryForObject(
                "select count(*) from transfers where initiator_id = ? and idempotency_key = ?", Long.class, owner.getId(), key);
        assertThat(storedTransfers).isEqualTo(1);
        assertThat(balanceOf(from)).isEqualByComparingTo("900.00");
        assertThat(balanceOf(to)).isEqualByComparingTo("100.00");
        assertThat(ledgerEntries(from)).isEqualTo(1);
        assertThat(ledgerEntries(to)).isEqualTo(1);
    }

    @Test
    void parallelTransfersInOppositeDirectionsAllCompleteWithoutDeadlock() throws Exception {
        User first = createUser();
        User second = createUser();
        Account accountA = createAccount(first, "1000.00");
        Account accountB = createAccount(second, "1000.00");
        List<Callable<TransferResult>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(transfer(first, "a-to-b-" + i + "-" + UUID.randomUUID(), accountA, accountB, new BigDecimal("10.00")));
            tasks.add(transfer(second, "b-to-a-" + i + "-" + UUID.randomUUID(), accountB, accountA, new BigDecimal("10.00")));
        }

        List<TransferResult> results = runConcurrently(tasks);

        assertThat(results).extracting(result -> result.view().status()).containsOnly(TransferStatus.COMPLETED);
        assertThat(balanceOf(accountA)).isEqualByComparingTo("1000.00");
        assertThat(balanceOf(accountB)).isEqualByComparingTo("1000.00");
        assertThat(ledgerEntries(accountA)).isEqualTo(20);
        assertThat(ledgerEntries(accountB)).isEqualTo(20);
    }
}
