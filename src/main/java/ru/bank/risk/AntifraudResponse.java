package ru.bank.risk;

/** score в диапазоне 0..1 (1 = почти наверняка мошенничество). */
public record AntifraudResponse(double score, String modelVersion) {}
