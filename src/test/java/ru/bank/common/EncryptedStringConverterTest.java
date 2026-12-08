package ru.bank.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.bank.support.TestProps;

class EncryptedStringConverterTest {

    private static final int IV_LENGTH = 12;
    private static final int TAG_LENGTH = 16;

    private EncryptedStringConverter converter;

    @BeforeEach
    void setUp() {
        converter = new EncryptedStringConverter(TestProps.defaults());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", "Zo\u00EB M\u00FCller \u5C71\u7530", "emoji \uD83D\uDE00 and spaces  ", "line\nbreak"})
    void decryptingEncryptedValueRestoresOriginal(String plain) {
        String stored = converter.convertToDatabaseColumn(plain);

        assertThat(converter.convertToEntityAttribute(stored)).isEqualTo(plain);
    }

    @Test
    void nullIsStoredAsNull() {
        assertThat(converter.convertToDatabaseColumn(null)).isNull();
    }

    @Test
    void nullIsReadAsNull() {
        assertThat(converter.convertToEntityAttribute(null)).isNull();
    }

    @Test
    void storedValueDoesNotContainPlaintext() {
        String stored = converter.convertToDatabaseColumn("secret-full-name");

        assertThat(stored).doesNotContain("secret-full-name");
        assertThat(new String(Base64.getDecoder().decode(stored))).doesNotContain("secret-full-name");
    }

    @Test
    void storedValueHasIvPlusCiphertextPlusTagLength() {
        String plain = "1234567890";

        byte[] raw = Base64.getDecoder().decode(converter.convertToDatabaseColumn(plain));

        assertThat(raw).hasSize(IV_LENGTH + plain.length() + TAG_LENGTH);
    }

    @Test
    void sameValueEncryptsToDifferentCiphertexts() {
        String first = converter.convertToDatabaseColumn("same-value");
        String second = converter.convertToDatabaseColumn("same-value");

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void modifiedCiphertextIsRejected() {
        byte[] raw = Base64.getDecoder().decode(converter.convertToDatabaseColumn("protected"));
        raw[raw.length - TAG_LENGTH - 1] ^= 0x01;
        String tampered = Base64.getEncoder().encodeToString(raw);

        assertThatThrownBy(() -> converter.convertToEntityAttribute(tampered))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Decryption failed");
    }

    @Test
    void modifiedAuthenticationTagIsRejected() {
        byte[] raw = Base64.getDecoder().decode(converter.convertToDatabaseColumn("protected"));
        raw[raw.length - 1] ^= 0x01;
        String tampered = Base64.getEncoder().encodeToString(raw);

        assertThatThrownBy(() -> converter.convertToEntityAttribute(tampered))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void modifiedIvIsRejected() {
        byte[] raw = Base64.getDecoder().decode(converter.convertToDatabaseColumn("protected"));
        raw[0] ^= 0x01;
        String tampered = Base64.getEncoder().encodeToString(raw);

        assertThatThrownBy(() -> converter.convertToEntityAttribute(tampered))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void valueEncryptedWithAnotherKeyIsRejected() {
        String otherKey = Base64.getEncoder().encodeToString("ffffffffffffffffffffffffffffffff".getBytes());
        EncryptedStringConverter other = new EncryptedStringConverter(TestProps.withSecurity(
                TestProps.security(TestProps.JWT_SECRET, otherKey, TestProps.OTP_PEPPER)));
        String stored = other.convertToDatabaseColumn("protected");

        assertThatThrownBy(() -> converter.convertToEntityAttribute(stored))
                .isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 16, 24, 31, 33, 64})
    void keyOfWrongLengthIsRejected(int length) {
        String key = Base64.getEncoder().encodeToString(new byte[length]);

        assertThatThrownBy(() -> new EncryptedStringConverter(TestProps.withSecurity(
                TestProps.security(TestProps.JWT_SECRET, key, TestProps.OTP_PEPPER))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }
}
