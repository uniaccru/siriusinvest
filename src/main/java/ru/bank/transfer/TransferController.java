package ru.bank.transfer;

import jakarta.validation.Valid;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.bank.common.ApiException;

@RestController
@RequestMapping("/api/transfers")
@RequiredArgsConstructor
public class TransferController {

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    private final TransferOrchestrator orchestrator;

    /** 201 - новый перевод, 200 - идемпотентный повтор. */
    @PostMapping
    public ResponseEntity<TransferView> create(@AuthenticationPrincipal Jwt jwt,
                                               @RequestHeader("Idempotency-Key") String idempotencyKey,
                                               @Valid @RequestBody CreateTransferRequest body) {
        if (!IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                    "Idempotency-Key must be 8-64 chars: letters, digits, '_' or '-'");
        }
        TransferResult result = orchestrator.create(UUID.fromString(jwt.getSubject()), idempotencyKey, body);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.view());
    }

    @PostMapping("/{id}/confirm")
    public TransferView confirm(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                                @Valid @RequestBody ConfirmTransferRequest body) {
        return orchestrator.confirm(UUID.fromString(jwt.getSubject()), id, body.otp());
    }

    @GetMapping("/{id}")
    public TransferView get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return orchestrator.get(UUID.fromString(jwt.getSubject()), id);
    }
}
