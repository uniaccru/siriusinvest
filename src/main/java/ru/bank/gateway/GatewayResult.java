package ru.bank.gateway;

public record GatewayResult(boolean approved, String reference, String declineReason) {}
