package ru.bank.common;

import org.springframework.http.HttpStatus;

/** Базовое прикладное исключение: HTTP-статус + машинный код ошибки. */
public class ApiException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }
}
