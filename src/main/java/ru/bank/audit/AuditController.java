package ru.bank.audit;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/audit")
@RequiredArgsConstructor
public class AuditController {

    private final AuditVerifier verifier;

    @GetMapping("/verify")
    public AuditVerifier.Result verify() {
        return verifier.verify();
    }
}
