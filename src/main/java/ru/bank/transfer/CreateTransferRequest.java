package ru.bank.transfer;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;

public record CreateTransferRequest(
        @NotNull @Pattern(regexp = "\\d{20}") String fromAccount,
        @NotNull @Pattern(regexp = "\\d{20}") String toAccount,
        @NotNull @DecimalMin("0.01") @Digits(integer = 15, fraction = 2) BigDecimal amount,
        @Pattern(regexp = "[A-Z]{3}") String currency) {}
