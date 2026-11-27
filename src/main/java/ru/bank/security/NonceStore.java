package ru.bank.security;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.bank.config.AppProperties;

/** Одноразовые nonce для защиты от повторной отправки подписанных запросов (replay). */
@Component
public class NonceStore {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final AppProperties props;

    public NonceStore(JdbcTemplate jdbc, Clock clock, AppProperties props) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.props = props;
    }

    /** true, если nonce ещё не встречался у этого пользователя. */
    public boolean register(UUID userId, String nonce, Instant now) {
        int inserted = jdbc.update(
                "insert into request_nonce (user_id, nonce, created_at) values (?, ?, ?) on conflict do nothing",
                userId, nonce, Timestamp.from(now));
        return inserted == 1;
    }

    /** Nonce старше двойного окна допустимого сдвига времени всё равно будут отклонены по timestamp. */
    @Scheduled(fixedDelay = 60_000)
    public void purge() {
        Instant threshold = Instant.now(clock).minus(props.security().hmacSkew().multipliedBy(2));
        jdbc.update("delete from request_nonce where created_at < ?", Timestamp.from(threshold));
    }
}
