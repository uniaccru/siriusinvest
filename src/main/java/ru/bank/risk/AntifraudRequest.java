package ru.bank.risk;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Контракт запроса к антифрод-модели (v1). Только признаки, без ПДн: ни ФИО, ни номеров счетов.
 * Состав полей согласуется с ML-командой; при изменении повышаем версию контракта в URL.
 */
public record AntifraudRequest(UUID transferId, BigDecimal amount, String currency,
                               int hourOfDayUtc, long outgoingCountInWindow, boolean newPayee) {}
