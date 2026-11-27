package ru.bank.transfer;

/** Канал доставки OTP (SMS / push). В проекте заменён логирующей заглушкой. */
public interface OtpSender {
    void send(Transfer transfer, String code);
}
