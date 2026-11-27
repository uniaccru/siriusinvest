package ru.bank.common;

/** Маскирование чувствительных значений для логов и аудита. */
public final class Masks {
    private Masks() {}

    public static String account(String number) {
        if (number == null || number.length() < 4) {
            return "****";
        }
        return "*".repeat(number.length() - 4) + number.substring(number.length() - 4);
    }
}
