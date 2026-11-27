package ru.bank.transfer;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record ConfirmTransferRequest(@NotNull @Pattern(regexp = "\\d{6}") String otp) {}
