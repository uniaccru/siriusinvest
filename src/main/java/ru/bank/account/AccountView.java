package ru.bank.account;

import java.math.BigDecimal;

public record AccountView(String number, String currency, BigDecimal balance, AccountStatus status) {
    public static AccountView from(Account a) {
        return new AccountView(a.getNumber(), a.getCurrency(), a.getBalance(), a.getStatus());
    }
}
