package ru.bank.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Random;
import java.nio.file.Path;
import java.nio.file.Files;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.UUID;
import ru.bank.account.Account;
import ru.bank.user.User;
import ru.bank.transfer.Transfer;
import ru.bank.transfer.TransferStatus;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import ru.bank.account.AccountRepository;
import ru.bank.ledger.SyntheticLedgerService;
import jakarta.persistence.EntityManager;
import ru.bank.transfer.TransferRepository;
import ru.bank.user.UserRepository;

class SyntheticDataSeederTest {
    @Test
    void disabledSeederNeverTouchesDatabase() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        UserRepository users = mock(UserRepository.class);
        SyntheticDataSeeder seeder = new SyntheticDataSeeder(users, mock(AccountRepository.class),
                mock(TransferRepository.class), mock(SyntheticLedgerService.class), mock(PasswordEncoder.class),
                Clock.systemUTC(), jdbc, mock(EntityManager.class), mock(PlatformTransactionManager.class), false, 100, 150, 42, "", "");
        seeder.run(new DefaultApplicationArguments(new String[0]));
        verifyNoInteractions(jdbc, users);
    }

    @Test
    void rejectsInvalidCountsBeforeDatabaseAccess() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        SyntheticDataSeeder seeder = new SyntheticDataSeeder(mock(UserRepository.class), mock(AccountRepository.class),
                mock(TransferRepository.class), mock(SyntheticLedgerService.class), mock(PasswordEncoder.class),
                Clock.systemUTC(), jdbc, mock(EntityManager.class), mock(PlatformTransactionManager.class), true, 100, 99, 42, "/tmp/example.tsv", "2025-01-01T00:00:00Z");
        assertThrows(IllegalArgumentException.class, () -> seeder.run(new DefaultApplicationArguments(new String[0])));
        verifyNoInteractions(jdbc);
    }

    @Test
    void datesAreReproducibleAndOrderedAcrossLeapYear() {
        Instant start = Instant.parse("2024-12-31T00:00:00Z");
        Random first = new Random(42), second = new Random(42);
        for (int i = 0; i < 1000; i++) {
            Instant user = SyntheticDataSeeder.userDate(first, start);
            assertEquals(user, SyntheticDataSeeder.userDate(second, start));
            var dates = SyntheticDataSeeder.accountDates(first, start, user);
            assertEquals(dates, SyntheticDataSeeder.accountDates(second, start, user));
            assertFalse(user.isBefore(start.atOffset(ZoneOffset.UTC).minusYears(1).toInstant()));
            assertFalse(dates.account().isBefore(user));
            assertTrue(dates.funding().isAfter(dates.account()));
            assertTrue(dates.funding().isBefore(start));
        }
    }

    @Test
    void existingDataPreventsRepeatWithoutCreatingCredentials(@TempDir Path dir) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select current_database()", String.class)).thenReturn("test_synthetic");
        UserRepository users = mock(UserRepository.class);
        when(users.count()).thenReturn(1L);
        Path credentials = dir.resolve("credentials.tsv");
        SyntheticDataSeeder seeder = new SyntheticDataSeeder(users, mock(AccountRepository.class),
                mock(TransferRepository.class), mock(SyntheticLedgerService.class), mock(PasswordEncoder.class),
                Clock.systemUTC(), jdbc, mock(EntityManager.class), mock(PlatformTransactionManager.class),
                true, 1, 1, 42, credentials.toString(), "2025-01-01T00:00:00Z");
        assertThrows(IllegalStateException.class, () -> seeder.run(new DefaultApplicationArguments()));
        assertFalse(Files.exists(credentials));
    }

    @Test
    void preparationErrorRemovesNewCredentials(@TempDir Path dir) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select current_database()", String.class)).thenReturn("test_synthetic");
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenThrow(new IllegalStateException("failure"));
        Path credentials = dir.resolve("credentials.tsv");
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        SyntheticDataSeeder seeder = new SyntheticDataSeeder(mock(UserRepository.class), mock(AccountRepository.class),
                mock(TransferRepository.class), mock(SyntheticLedgerService.class), encoder, Clock.systemUTC(),
                jdbc, mock(EntityManager.class), manager, true, 1, 1, 42,
                credentials.toString(), "2025-01-01T00:00:00Z");
        assertThrows(IllegalStateException.class, () -> seeder.run(new DefaultApplicationArguments()));
        assertFalse(Files.exists(credentials));
        verifyNoInteractions(manager);
    }

    @Test
    void transactionErrorRollsBackAndPreservesCredentials(@TempDir Path dir) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select current_database()", String.class)).thenReturn("test_synthetic");
        when(jdbc.queryForObject("select pg_advisory_xact_lock(7270002)", Object.class))
                .thenThrow(new IllegalStateException("failure"));
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenReturn("hash");
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        Path credentials = dir.resolve("credentials.tsv");
        SyntheticDataSeeder seeder = new SyntheticDataSeeder(mock(UserRepository.class), mock(AccountRepository.class),
                mock(TransferRepository.class), mock(SyntheticLedgerService.class), encoder, Clock.systemUTC(),
                jdbc, mock(EntityManager.class), manager, true, 1, 1, 42,
                credentials.toString(), "2025-01-01T00:00:00Z");
        assertThrows(IllegalStateException.class, () -> seeder.run(new DefaultApplicationArguments()));
        verify(manager).rollback(any());
        assertTrue(Files.exists(credentials));
    }

    @Test
    void idsAndAccountReferencesSurvivePeriodicClear(@TempDir Path dir) throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select current_database()", String.class)).thenReturn("test_synthetic");
        UserRepository users = mock(UserRepository.class);
        AccountRepository accounts = mock(AccountRepository.class);
        TransferRepository transfers = mock(TransferRepository.class);
        when(users.save(any(User.class))).thenAnswer(call -> { User u = call.getArgument(0); ReflectionTestUtils.setField(u, "id", UUID.randomUUID()); return u; });
        when(accounts.save(any(Account.class))).thenAnswer(call -> { Account a = call.getArgument(0); ReflectionTestUtils.setField(a, "id", UUID.randomUUID()); return a; });
        when(transfers.save(any(Transfer.class))).thenAnswer(call -> { Transfer t = call.getArgument(0); ReflectionTestUtils.setField(t, "id", UUID.randomUUID()); return t; });
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        when(encoder.encode(any())).thenReturn("hash");
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        EntityManager em = mock(EntityManager.class);
        SyntheticLedgerService ledger = mock(SyntheticLedgerService.class);
        SyntheticDataSeeder seeder = new SyntheticDataSeeder(users, accounts, transfers, ledger, encoder,
                Clock.systemUTC(), jdbc, em, manager, true, 101, 101, 42,
                dir.resolve("credentials.tsv").toString(), "2025-01-01T00:00:00Z");
        seeder.run(new DefaultApplicationArguments());
        verify(em, times(2)).clear();
        verify(ledger, times(101)).post(any(), any(), any(), any(), eq("RUB"), eq(Instant.parse("2024-12-31T23:59:59Z")));
        verify(manager).commit(any());
        var order = inOrder(encoder, manager);
        order.verify(encoder, times(102)).encode(any());
        order.verify(manager).getTransaction(any());
        var transfersCaptor = org.mockito.ArgumentCaptor.forClass(Transfer.class);
        verify(transfers, times(101)).save(transfersCaptor.capture());
        assertTrue(transfersCaptor.getAllValues().stream().allMatch(t -> t.getStatus() == TransferStatus.COMPLETED
                && t.getFromAccountId() != null && t.getToAccountId() != null
                && t.getCreatedAt().equals(t.getCompletedAt())));
    }

    @Test
    void existingCredentialsFileIsNeverOverwritten(@TempDir Path dir) throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("select current_database()", String.class)).thenReturn("test_synthetic");
        Path credentials = dir.resolve("credentials.tsv");
        Files.writeString(credentials, "sentinel");
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        SyntheticDataSeeder seeder = new SyntheticDataSeeder(mock(UserRepository.class), mock(AccountRepository.class),
                mock(TransferRepository.class), mock(SyntheticLedgerService.class), mock(PasswordEncoder.class),
                Clock.systemUTC(), jdbc, mock(EntityManager.class), manager, true, 1, 1, 42,
                credentials.toString(), "2025-01-01T00:00:00Z");
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> seeder.run(new DefaultApplicationArguments()));
        assertEquals("sentinel", Files.readString(credentials));
        verifyNoInteractions(manager);
    }
}
