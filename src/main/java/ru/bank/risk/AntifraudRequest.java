package ru.bank.risk;

import java.math.BigDecimal;
import com.fasterxml.jackson.annotation.JsonProperty;

/** Request contract for the four-feature recipient model (v2). */
public record AntifraudRequest(
        @JsonProperty("amount_numeric") BigDecimal amountNumeric,
        int hour,
        @JsonProperty("day_of_week") int dayOfWeek,
        @JsonProperty("has_previous_success") int hasPreviousSuccess) {}
