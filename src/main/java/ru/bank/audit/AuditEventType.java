package ru.bank.audit;

public final class AuditEventType {
    private AuditEventType() {}

    public static final String LOGIN_OK = "LOGIN_OK";
    public static final String LOGIN_FAILED = "LOGIN_FAILED";
    public static final String SECURITY_HMAC_REJECTED = "SECURITY_HMAC_REJECTED";
    public static final String TRANSFER_CREATED = "TRANSFER_CREATED";
    public static final String TRANSFER_REJECTED = "TRANSFER_REJECTED";
    public static final String TRANSFER_CHALLENGED = "TRANSFER_CHALLENGED";
    public static final String TRANSFER_COMPLETED = "TRANSFER_COMPLETED";
    public static final String TRANSFER_FAILED = "TRANSFER_FAILED";
    public static final String TRANSFER_EXPIRED = "TRANSFER_EXPIRED";
    public static final String OTP_CONFIRMED = "OTP_CONFIRMED";
    public static final String OTP_FAILED = "OTP_FAILED";
}
