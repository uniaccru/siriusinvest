package ru.bank.risk;

/** Порт к антифрод-модели. Реализации: StubAntifraudClient (по умолчанию) и HttpAntifraudClient. */
public interface AntifraudClient {
    AntifraudResponse score(AntifraudRequest request);
}
