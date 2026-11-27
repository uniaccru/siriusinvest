package ru.bank.ledger;

import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.bank.account.Account;
import ru.bank.account.AccountService;
import ru.bank.common.ApiException;

@RestController
@RequestMapping("/api/accounts")
@RequiredArgsConstructor
public class LedgerController {

    private final AccountService accounts;
    private final LedgerEntryRepository entries;

    @GetMapping("/{number}/statement")
    public List<StatementLine> statement(@AuthenticationPrincipal Jwt jwt,
                                         @PathVariable String number,
                                         @RequestParam(defaultValue = "0") int page,
                                         @RequestParam(defaultValue = "50") int size) {
        if (!number.matches("\\d{20}")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ACCOUNT_NUMBER", "Account number must be 20 digits");
        }
        Account account = accounts.requireOwned(number, UUID.fromString(jwt.getSubject()));
        int safeSize = Math.min(Math.max(size, 1), 100);
        return entries.findByAccountIdOrderByIdDesc(account.getId(), PageRequest.of(Math.max(page, 0), safeSize))
                .map(StatementLine::from)
                .getContent();
    }
}
