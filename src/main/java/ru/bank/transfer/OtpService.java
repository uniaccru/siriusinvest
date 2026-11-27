package ru.bank.transfer;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.UUID;
import org.springframework.stereotype.Service;
import ru.bank.common.Crypto;
import ru.bank.config.AppProperties;

/** OTP хранится только в виде HMAC(pepper, transferId:code). Код привязан к конкретному переводу. */
@Service
public class OtpService {

    private final SecureRandom random = new SecureRandom();
    private final byte[] pepper;

    public OtpService(AppProperties props) {
        this.pepper = props.security().otpPepper().getBytes(StandardCharsets.UTF_8);
    }

    public String generate() {
        return String.format("%06d", random.nextInt(1_000_000));
    }

    public String hash(UUID transferId, String code) {
        return Crypto.hmacSha256Hex(pepper, transferId + ":" + code);
    }

    public boolean matches(UUID transferId, String code, String expectedHash) {
        return Crypto.constantTimeEquals(hash(transferId, code), expectedHash);
    }
}
