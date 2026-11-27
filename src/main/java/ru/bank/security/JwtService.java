package ru.bank.security;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import ru.bank.config.AppProperties;
import ru.bank.user.User;

@Service
public class JwtService {

    private final JwtEncoder encoder;
    private final Clock clock;
    private final AppProperties props;

    public JwtService(JwtEncoder encoder, Clock clock, AppProperties props) {
        this.encoder = encoder;
        this.clock = clock;
        this.props = props;
    }

    public long ttlSeconds() {
        return props.security().jwtTtl().getSeconds();
    }

    public String issue(User user) {
        Instant now = Instant.now(clock);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("bank-transfer")
                .subject(user.getId().toString())
                .issuedAt(now)
                .expiresAt(now.plus(props.security().jwtTtl()))
                .claim("roles", List.of(user.getRole().name()))
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
