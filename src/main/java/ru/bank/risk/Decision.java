package ru.bank.risk;

/** Порядок важен: чем позже в enum, тем строже решение. */
public enum Decision {
    ALLOW, CHALLENGE, DENY;

    public static Decision worst(Decision a, Decision b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }
}
