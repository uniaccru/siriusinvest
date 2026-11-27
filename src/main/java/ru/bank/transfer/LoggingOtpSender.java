package ru.bank.transfer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/** MOCK: пишет код в лог, чтобы можно было пройти сценарий подтверждения. В проде заменить на SMS/push-провайдера. */
@Slf4j
@Component
public class LoggingOtpSender implements OtpSender {

    @Override
    public void send(Transfer transfer, String code) {
        log.warn("[MOCK OTP] transfer={} code={}", transfer.getId(), code);
    }
}
