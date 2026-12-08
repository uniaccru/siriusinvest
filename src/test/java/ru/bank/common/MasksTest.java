package ru.bank.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class MasksTest {

    @ParameterizedTest
    @CsvSource({
            "40817810099910004312, ****************4312",
            "12345,                *2345",
            "1234,                 1234"
    })
    void accountKeepsOnlyLastFourCharacters(String number, String expected) {
        assertThat(Masks.account(number)).isEqualTo(expected);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"1", "12", "123"})
    void tooShortOrMissingAccountIsFullyMasked(String number) {
        assertThat(Masks.account(number)).isEqualTo("****");
    }

    @ParameterizedTest
    @ValueSource(strings = {"40817810099910004312", "123456789"})
    void maskedAccountHasSameLengthAsOriginal(String number) {
        assertThat(Masks.account(number)).hasSameSizeAs(number);
    }
}
