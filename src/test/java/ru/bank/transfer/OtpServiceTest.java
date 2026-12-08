package ru.bank.transfer;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import ru.bank.support.TestProps;

class OtpServiceTest {

    private static final UUID TRANSFER_ID = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
    private static final String CODE = "042731";
    private static final String HMAC_OF_TRANSFER_AND_CODE = "bc1f3967bb9b23abd468c1094de289e3de2383772e8634b1c877494081e910da";

    private OtpService service;

    @BeforeEach
    void setUp() {
        service = serviceWithPepper(TestProps.OTP_PEPPER);
    }

    private static OtpService serviceWithPepper(String pepper) {
        return new OtpService(TestProps.withSecurity(
                TestProps.security(TestProps.JWT_SECRET, TestProps.ENCRYPTION_KEY, pepper)));
    }

    @RepeatedTest(100)
    void generatedCodeIsSixDigits() {
        assertThat(service.generate()).matches("\\d{6}");
    }

    @Test
    void generatedCodesAreNotConstant() {
        long distinct = Stream.generate(service::generate).limit(50).distinct().count();

        assertThat(distinct).isGreaterThan(1);
    }

    @Test
    void hashIsHmacSha256OfTransferIdAndCodeWithPepper() {
        assertThat(service.hash(TRANSFER_ID, CODE)).isEqualTo(HMAC_OF_TRANSFER_AND_CODE);
    }

    @Test
    void hashIsDeterministic() {
        assertThat(service.hash(TRANSFER_ID, CODE)).isEqualTo(service.hash(TRANSFER_ID, CODE));
    }

    @Test
    void hashDependsOnTransferId() {
        assertThat(service.hash(UUID.randomUUID(), CODE)).isNotEqualTo(service.hash(TRANSFER_ID, CODE));
    }

    @Test
    void hashDependsOnCode() {
        assertThat(service.hash(TRANSFER_ID, "000000")).isNotEqualTo(service.hash(TRANSFER_ID, CODE));
    }

    @Test
    void hashDependsOnPepper() {
        OtpService otherPepper = serviceWithPepper("another-pepper");

        assertThat(otherPepper.hash(TRANSFER_ID, CODE)).isNotEqualTo(service.hash(TRANSFER_ID, CODE));
    }

    @Test
    void correctCodeMatchesItsHash() {
        String stored = service.hash(TRANSFER_ID, CODE);

        assertThat(service.matches(TRANSFER_ID, CODE, stored)).isTrue();
    }

    @Test
    void wrongCodeDoesNotMatch() {
        String stored = service.hash(TRANSFER_ID, CODE);

        assertThat(service.matches(TRANSFER_ID, "000000", stored)).isFalse();
    }

    @Test
    void codeIsBoundToTheTransferItWasIssuedFor() {
        String stored = service.hash(TRANSFER_ID, CODE);

        assertThat(service.matches(UUID.randomUUID(), CODE, stored)).isFalse();
    }

    @Test
    void missingStoredHashNeverMatches() {
        assertThat(service.matches(TRANSFER_ID, CODE, null)).isFalse();
    }

    @Test
    void codeDoesNotMatchHashMadeWithAnotherPepper() {
        String foreignHash = serviceWithPepper("another-pepper").hash(TRANSFER_ID, CODE);

        assertThat(service.matches(TRANSFER_ID, CODE, foreignHash)).isFalse();
    }
}
