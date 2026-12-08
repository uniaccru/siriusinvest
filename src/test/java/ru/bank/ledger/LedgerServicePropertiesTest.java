package ru.bank.ledger;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import ru.bank.account.Account;
import ru.bank.ledger.LedgerHarness.Op;

class LedgerServicePropertiesTest {

    private static final int ACCOUNTS = 4;
    private static final String INITIAL_BALANCE = "10000.00";
    private static final String PER_TRANSFER_LIMIT = "3000.00";
    private static final String DAILY_LIMIT = "8000.00";
    private static final int TRIES = 200;

    @Provide
    Arbitrary<List<Op>> transfers() {
        Arbitrary<Op> op = Combinators.combine(
                        Arbitraries.integers().between(0, ACCOUNTS - 1),
                        Arbitraries.integers().between(0, ACCOUNTS - 1),
                        Arbitraries.longs().between(1L, 400_000L))
                .as(Op::new)
                .filter(candidate -> candidate.from() != candidate.to());
        return op.list().ofMaxSize(40);
    }

    private static LedgerHarness newHarness() {
        return new LedgerHarness(ACCOUNTS, INITIAL_BALANCE, PER_TRANSFER_LIMIT, DAILY_LIMIT);
    }

    private static BigDecimal sum(List<LedgerEntry> entries, Direction direction) {
        return entries.stream().filter(entry -> entry.getDirection() == direction)
                .map(LedgerEntry::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    @Property(tries = TRIES)
    boolean totalMoneyIsConserved(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);

        return harness.totalBalance().compareTo(harness.totalInitialBalance()) == 0;
    }

    @Property(tries = TRIES)
    boolean noRegularAccountEverGoesNegative(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);

        return harness.balances().stream().allMatch(balance -> balance.signum() >= 0);
    }

    @Property(tries = TRIES)
    boolean totalDebitsEqualTotalCredits(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);

        return sum(harness.entries(), Direction.DEBIT).compareTo(sum(harness.entries(), Direction.CREDIT)) == 0;
    }

    @Property(tries = TRIES)
    boolean everyPostedTransferHasExactlyOneDebitAndOneCreditOfTheSameAmount(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);
        Map<UUID, List<LedgerEntry>> byTransfer = harness.entries().stream()
                .collect(Collectors.groupingBy(LedgerEntry::getTransferId));

        return byTransfer.values().stream().allMatch(pair -> pair.size() == 2
                && sum(pair, Direction.DEBIT).signum() > 0
                && sum(pair, Direction.DEBIT).compareTo(sum(pair, Direction.CREDIT)) == 0);
    }

    @Property(tries = TRIES)
    boolean ledgerExplainsEveryBalance(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);

        return harness.accounts().stream().allMatch(account -> {
            List<LedgerEntry> own = harness.entries().stream()
                    .filter(entry -> entry.getAccountId().equals(account.getId())).toList();
            BigDecimal expected = harness.initialBalanceOf(account)
                    .add(sum(own, Direction.CREDIT)).subtract(sum(own, Direction.DEBIT));
            return expected.compareTo(account.getBalance()) == 0;
        });
    }

    @Property(tries = TRIES)
    boolean lastEntryOfEachAccountCarriesItsCurrentBalance(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);

        return harness.accounts().stream().allMatch(account -> harness.entries().stream()
                .filter(entry -> entry.getAccountId().equals(account.getId()))
                .reduce((first, second) -> second)
                .map(last -> last.getBalanceAfter().compareTo(account.getBalance()) == 0)
                .orElse(true));
    }

    @Property(tries = TRIES)
    boolean rejectedTransfersLeaveNoTrace(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness();
        for (Op op : ops) {
            List<BigDecimal> balancesBefore = harness.balances();
            int entriesBefore = harness.entries().size();
            boolean posted = harness.apply(op);
            if (!posted && (!balancesBefore.equals(harness.balances()) || entriesBefore != harness.entries().size())) {
                return false;
            }
        }
        return true;
    }

    @Property(tries = TRIES)
    boolean postedTransfersRespectThePerTransferLimit(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);
        BigDecimal limit = new BigDecimal(PER_TRANSFER_LIMIT);

        return harness.entries().stream().allMatch(entry -> entry.getAmount().compareTo(limit) <= 0);
    }

    @Property(tries = TRIES)
    boolean dailyDebitsNeverExceedTheDailyLimit(@ForAll("transfers") List<Op> ops) {
        LedgerHarness harness = newHarness().applyAll(ops);
        BigDecimal limit = new BigDecimal(DAILY_LIMIT);

        return harness.accounts().stream().map(Account::getId).allMatch(id -> {
            List<LedgerEntry> own = harness.entries().stream()
                    .filter(entry -> entry.getAccountId().equals(id)).toList();
            return sum(own, Direction.DEBIT).compareTo(limit) <= 0;
        });
    }
}
