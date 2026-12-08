package ru.bank.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class CryptoTest {

    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    private static final String ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String RFC4231_CASE2_HMAC = "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843";

    @ParameterizedTest
    @CsvSource({
            "'',     " + EMPTY_SHA256,
            "abc,    " + ABC_SHA256
    })
    void sha256HexMatchesKnownVectors(String input, String expected) {
        assertThat(Crypto.sha256Hex(input)).isEqualTo(expected);
    }

    @Test
    void sha256HexOfStringEqualsSha256HexOfUtf8Bytes() {
        String input = "payment 100.00 \u20AC for Zo\u00EB";

        assertThat(Crypto.sha256Hex(input)).isEqualTo(Crypto.sha256Hex(input.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void sha256HexIsLowercaseHexOfFixedLength() {
        assertThat(Crypto.sha256Hex("any")).matches("[0-9a-f]{64}");
    }

    @Test
    void hmacSha256HexMatchesRfc4231Vector() {
        String actual = Crypto.hmacSha256Hex("Jefe".getBytes(StandardCharsets.UTF_8), "what do ya want for nothing?");

        assertThat(actual).isEqualTo(RFC4231_CASE2_HMAC);
    }

    @Test
    void hmacSha256HexDependsOnKey() {
        String first = Crypto.hmacSha256Hex("key-one".getBytes(StandardCharsets.UTF_8), "data");
        String second = Crypto.hmacSha256Hex("key-two".getBytes(StandardCharsets.UTF_8), "data");

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void hmacSha256HexDependsOnData() {
        byte[] key = "key".getBytes(StandardCharsets.UTF_8);

        assertThat(Crypto.hmacSha256Hex(key, "data-one")).isNotEqualTo(Crypto.hmacSha256Hex(key, "data-two"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", "same-value", "Zo\u00EB"})
    void constantTimeEqualsIsTrueForEqualStrings(String value) {
        assertThat(Crypto.constantTimeEquals(value, new String(value))).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
            "abc, abd",
            "abc, ab",
            "abc, abcd",
            "abc, ABC",
            "'', a"
    })
    void constantTimeEqualsIsFalseForDifferentStrings(String first, String second) {
        assertThat(Crypto.constantTimeEquals(first, second)).isFalse();
    }

    @ParameterizedTest
    @NullSource
    void constantTimeEqualsIsFalseWhenFirstArgumentIsNull(String first) {
        assertThat(Crypto.constantTimeEquals(first, "value")).isFalse();
    }

    @ParameterizedTest
    @NullSource
    void constantTimeEqualsIsFalseWhenSecondArgumentIsNull(String second) {
        assertThat(Crypto.constantTimeEquals("value", second)).isFalse();
    }

    @Test
    void constantTimeEqualsIsFalseWhenBothArgumentsAreNull() {
        assertThat(Crypto.constantTimeEquals(null, null)).isFalse();
    }
}
