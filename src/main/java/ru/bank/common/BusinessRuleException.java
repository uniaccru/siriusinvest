package ru.bank.common;

import org.springframework.http.HttpStatus;

/** Нарушение бизнес-правила (недостаточно средств, лимит, счёт заблокирован и т.д.). */
public class BusinessRuleException extends ApiException {
    public BusinessRuleException(String code, String message) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, code, message);
    }
}
