package ru.bank.security;

public record TokenResponse(String accessToken, String tokenType, long expiresInSeconds) {}
