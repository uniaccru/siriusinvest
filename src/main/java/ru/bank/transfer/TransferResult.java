package ru.bank.transfer;

/** created = false означает идемпотентный повтор уже принятого запроса. */
public record TransferResult(TransferView view, boolean created) {}
