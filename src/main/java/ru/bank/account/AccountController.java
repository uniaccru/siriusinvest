package ru.bank.account;

import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.bank.common.ApiException;

@RestController
@RequestMapping("/api/accounts")
@RequiredArgsConstructor
public class AccountController {

    private final AccountService accounts;

    @GetMapping
    public List<AccountView> mine(@AuthenticationPrincipal Jwt jwt) {
        return accounts.listOwned(UUID.fromString(jwt.getSubject())).stream().map(AccountView::from).toList();
    }

    @GetMapping("/{number}")
    public AccountView one(@AuthenticationPrincipal Jwt jwt, @PathVariable String number) {
        if (!number.matches("\\d{20}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNT_NUMBER", "Account number must be 20 digits");
        }
        return AccountView.from(accounts.requireOwned(number, UUID.fromString(jwt.getSubject())));
    }
}
